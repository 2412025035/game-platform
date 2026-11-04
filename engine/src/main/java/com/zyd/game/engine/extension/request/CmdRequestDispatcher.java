package com.zyd.game.engine.extension.request;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.extension.request.CmdRequestListener;
import com.zyd.game.engine.api.extension.request.CmdRequestType;
import com.zyd.game.engine.extension.ExtensionManager;
import com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.message.cmd.CmdRequest;

/**
 * 扩展请求分发器，基于命令字(cmd)将请求路由到对应的 {@link CmdRequestListener}。
 * <p>
 * 通过反射扫描 Extension 实例中标注了特定注解（如 {@link ListenCmdPbRequest}）的方法，
 * 自动注册为监听器。收到请求时根据 cmd 查找并调用对应的监听器。
 * <p>
 * 每种 {@link CmdRequestType} 拥有独立的分发器实例。
 *
 * @see CmdRequestType
 * @see CmdRequestListener
 * @see ExtensionManager
 */
public class CmdRequestDispatcher {

	private final CmdRequestType focusOnType;
	/**
	 * cmd 到监听器的映射。
	 * <p>
	 * 用 {@link ConcurrentHashMap} 而不是 {@code HashMap}：注册发生在启动期
	 * （{@code Extension#setServerContext} → {@code ExtensionManager#addListeners}），
	 * 而 {@link #dispatch} 在 actor 串行上下文（另一个线程）里读。过去靠"启动线程先于 lane 线程"
	 * 这条<b>隐式</b> happens-before 兜住，属于碰巧安全；一旦有人在运行期热加监听器
	 * （{@code ExtensionManager#addListeners} 是 public），{@code HashMap} 的并发读写在扩容期
	 * 会丢数据甚至死循环。
	 * <p>
	 * 注意：并发安全只是让"误用"不至于静默损坏数据，<b>约定仍然是"只在启动期注册"</b>。
	 */
	private final Map<Object, CmdRequestListener> cmd_CmdRequestListener = new ConcurrentHashMap<>();

	/**
	 * 注册期互斥锁（显式 {@link ReentrantLock}，不用 {@code synchronized}，见仓库约定 §二）。
	 * <p>
	 * <b>它保证什么</b>：两次并发的 {@link #addListeners(Object)} 不会交错执行，
	 * 因此同一次注册里的多个 {@code put} 之间不会插入另一次注册的 {@code put}。
	 * 这样"注册过程的日志顺序"与"实际写入顺序"一致，排查重复注册时不会被交错日志误导。
	 * <p>
	 * <b>它不保证什么</b>：<b>不</b>让一次注册对 {@link #dispatch} 表现为原子可见 ——
	 * {@code dispatch} 是<b>无锁</b>的（它在 actor 串行上下文里跑，不该为注册期的操作付锁开销），
	 * 所以它仍可能看到"注册到一半"的映射。这不是缺陷，而是契约：
	 * <b>监听器只在启动期注册</b>，运行期注册属于误用。
	 * <p>
	 * <b>为什么不能靠 map 自己解决</b>：{@code ConcurrentHashMap} 只保证单次
	 * {@code put}/{@code get} 的线程安全，跨多次 {@code put} 的批次语义它不负责；
	 * 而"批次语义"又恰恰不是本类要提供的（见上）。保留这把锁，是为了让"运行期误注册"
	 * 退化成"慢 + 日志有序"，而不是"两个注册线程互相踩踏"。
	 */
	private final ReentrantLock listenerRegistrationLock = new ReentrantLock();

	public CmdRequestDispatcher(CmdRequestType focusOnType) {
		this.focusOnType = focusOnType;
	}

	public void addListeners(Object instance) {
		listenerRegistrationLock.lock();
		try {
			for (Class<?> clazz = instance.getClass(); clazz != null && clazz != Object.class; clazz = clazz.getSuperclass()) {
				for (Method method : clazz.getDeclaredMethods()) {
					Annotation anno = method.getAnnotation(focusOnType.listenAnnoClass);
					if (anno == null) {
						continue;
					}
					Class<?>[] requiredParameterTypes = focusOnType.methodRequiredParameterTypes;
					if (!isCompatible(method.getParameterTypes(), requiredParameterTypes)) {
						EngineLogger.defaultLog.warn("<CmdRequestDispatcher> Method({}({})) is not compatible to {}.", method.getName(),
								Arrays.toString(method.getParameterTypes()), Arrays.toString(requiredParameterTypes));
						continue;
					}
					try {
						CmdRequestListener listener = focusOnType.createCmdRequestListener(anno, instance, method);
						cmd_CmdRequestListener.put(listener.getCmd(), listener);
					} catch (Throwable t) {
						EngineLogger.defaultLog.error("<CmdRequestDispatcher> Create CmdRequestListener error. class={}, method={}, type={}.", clazz.getName(),
								method.getName(), focusOnType, t);
					}
				}
			}
		} finally {
			listenerRegistrationLock.unlock();
		}
	}

	private static boolean isCompatible(Class<?>[] a1, Class<?>[] a2) {
		if (a1 == a2) {
			return true;
		}
		if (a1 == null || a2 == null) {
			return false;
		}
		int length = a1.length;
		if (a2.length != length) {
			return false;
		}
		for (int i = 0; i < length; i++) {
			Class<?> clazz1 = a1[i];
			Class<?> clazz2 = a2[i];
			if (!(clazz1 == null ? clazz2 == null : clazz2.isAssignableFrom(clazz1))) {
				return false;
			}
		}
		return true;
	}

	public void dispatch(CmdRequest request, Session recipient, int inByteNum) {
		Object cmd = request.getCmd();
		CmdRequestListener listener = cmd_CmdRequestListener.get(cmd);
		if (listener == null) {
			EngineLogger.defaultLog.warn("<CmdRequestDispatcher> Can't find CmdRequestListener, while cmd is {}", cmd);
			return;
		}
		try {
			listener.notify(request, recipient);
		} catch (Throwable t) {
			EngineLogger.defaultLog.error("", t);
		}
	}
}