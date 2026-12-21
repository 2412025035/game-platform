package com.zyd.game.engine.api.extension.request.pb;

import com.zyd.game.engine.api.extension.request.CmdRequestListener;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.message.cmd.CmdPbRequest;
import com.zyd.game.engine.api.message.cmd.CmdRequest;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.protobuf.support.ProtobufMappingPool;
import com.zyd.game.protobuf.support.ProtobufMappingPool.ProtobufMappingType;
import com.zyd.game.protobuf.support.ProtobufMessage;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;

/**
 * Protobuf 请求监听器，通过反射调用 Extension 上标注了 {@link ListenCmdPbRequest} 的方法。
 * <p>
 * 处理流程（顺序即代码顺序，我按「越便宜、越该先拒」排的）：
 * <ol>
 *   <li>检查会话是否即将关闭，是则忽略</li>
 *   <li>检查会话是否已验证（若方法最后一个参数不是 Session 则要求已验证）</li>
 *   <li>根据 cmd 从 {@link ProtobufMappingPool} 查找消息类名</li>
 *   <li>将原始字节反序列化为 ProtobufMessage</li>
 *   <li>反射调用业务方法：method.invoke(instance, cmd, message, session)</li>
 * </ol>
 * <p>
 * <b>第 2 步是我加的一条防线，它有一个必须记住的前提</b>：登录请求本身在未验证会话上到达，
 * 所以登录那个 cmd 的监听方法<b>必须</b>把最后一个参数写成 {@code Session} —— 我把
 * 「参数类型」当成「这条 cmd 是否需要已验证」的声明，省掉了一个额外的注解属性；
 * 代价是写错签名时的现象是「登录永远超时」而不是编译错误。
 * <p>
 * <b>并发约定</b>：本类无状态可写（字段在构造期一次性赋值），实例被多会话共享；
 * {@link #notify} 的调用发生在会话串行上下文里，因此 {@code method.invoke} 不会并发进入同一会话的业务方法。
 *
 * @see ListenCmdPbRequest
 */
public class CmdPbRequestListener implements CmdRequestListener {

	private final String cmd;
	private final Object instance;
	private Method method;
	private Class<?> lastParameterType;
	private final boolean sessionMustBeValidated;

	public CmdPbRequestListener(Class<?> listenAnnoClass, Annotation anno, Object instance, Method method) throws Throwable {
		this.cmd = (String) listenAnnoClass.getMethod("value").invoke(anno);
		this.instance = instance;
		method.setAccessible(true);
		this.method = method;
		Class<?>[] parameterTypes = method.getParameterTypes();
		this.lastParameterType = parameterTypes[parameterTypes.length - 1];
		this.sessionMustBeValidated = lastParameterType != Session.class;
	}

	@Override
	public void notify(CmdRequest request, Session recipient) throws Throwable {
		CmdPbRequest cmdPbRequest = (CmdPbRequest) request;
		if (recipient.isWillClose()) {
			return;
		}
		if (sessionMustBeValidated && !recipient.isValidated()) {
			EngineLogger.defaultLog.warn("<CmdPbRequestListener> session must be validated, while cmd={}, msgType={}, {}", cmdPbRequest.getCmd(),
					cmdPbRequest.getMessageType(), recipient);
			return;
		}
		String msgClsName = ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.REQUEST, cmdPbRequest.getCmd());
		if (msgClsName == null) {
			EngineLogger.defaultLog.warn("<CmdPbRequestListener> NOT EXIST cmd2Msg mapping! cmd={}, msgType={}, {}", cmdPbRequest.getCmd(),
					cmdPbRequest.getMessageType(), recipient);
			return;
		}
		ProtobufMessage message = cmdPbRequest.toProtobufMessage(msgClsName);
		if (EngineLogger.defaultLog.isDebugEnabled()) {
			EngineLogger.defaultLog.debug("<CmdPbRequestListener> >> CmdPbRequest[cmd={}, msgType={}, msg={}], session={}", cmdPbRequest.getCmd(),
					cmdPbRequest.getMessageType(), message, recipient);
		}
		method.invoke(instance, cmd, message, recipient.getPropValue(lastParameterType));
	}

	@Override
	public Object getCmd() {
		return cmd;
	}

	/**
	 * 被反射调用的业务实例（只读）。
	 *
	 * <p>供启动期的索引扫描使用（例如风控按实例上的注解建指令分类表），
	 * 不参与运行期分发。
	 */
	public Object listenerInstance() {
		return instance;
	}
}