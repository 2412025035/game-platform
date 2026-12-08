package com.zyd.game.engine.session;
import com.zyd.game.engine.api.session.SessionCommonEvent;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;

import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.event.EventBus;
import com.zyd.game.engine.api.event.EventDispatcher;
import com.zyd.game.engine.api.event.EventSubscriber;

/**
 * 服务器事件总线提供者，创建和管理服务器级别的 {@link EventBus}。
 * <p>
 * 当前提供 SessionCommonEventBus，用于分发会话相关事件（关闭、空闲等）。
 * 事件分发时会将任务提交到会话 actor 通道（{@link SessionRequestLane}），
 * 保证事件在会话绑定的串行上下文中执行。
 * <p>
 * <b>为什么它不再是 {@code Command}</b>：它曾经继承 {@code Command} 并被挂进引擎命令链，
 * 但 {@code _executeOnce} 与 {@code _rollbackOnce} 都是空实现 —— 它在命令链里占了一个位置、
 * 隐含了一个顺序约束，却什么都不做。真正的初始化发生在构造函数里（创建并登记事件总线），
 * 生命周期与引擎命令链无关。空实现留在链上会误导后来者以为"事件总线必须在这里启动"，
 * 也会让 {@code LifecycleStage} 多出一个没有实际意义的阶段。
 *
 * @see EventBus
 * @see SessionCommonEvent
 */
public class EventBusProvider {

	public static class EventBusIdentifiers {
		/**
		 * 会话公共事件总线的 id。
		 *
		 * <p>
		 * <b>它只是一个标签，不是跨进程契约</b>（2026-10-14 核实）：{@link EventBus} 把 id 存进
		 * 私有字段，<b>全仓没有任何读取点</b>（无 getter，也没有"按名字找总线"的注册表），
		 * 订阅是按 <b>bus 对象</b>登记的（{@code registerByReflection} 只读方法参数类型）。
		 * 所以改它不会影响任何订阅关系 —— 历史上前缀是外部的产品名 {@code MS-}，与自有代码无关。
		 */
		public static final String SESSION_COMMON = "engine-session-common-event-bus";
	}

	private final ArrayList<EventBus> eventBusList = new ArrayList<EventBus>();
	private final SessionCommonEventBus sessionCommonEventBus;

	/**
	 * <b>无参</b>（backlog 第 15 条）：构造期不读引擎的任何东西，旧的
	 * {@code GameServerEngine} 形参只被赋给一个 {@code @SuppressWarnings("unused")} 字段、
	 * 全仓零读取点 —— 留着它会让"想在用例里建一条事件总线"变成"先造一个引擎"。
	 */
	public EventBusProvider() {
		this.sessionCommonEventBus = new SessionCommonEventBus();
		this.eventBusList.add(sessionCommonEventBus.eventBus);
	}

	public Collection<EventBus> getEventBuses() {
		return eventBusList;
	}

	public EventBus getSessionCommonEventBus() {
		return sessionCommonEventBus.eventBus;
	}

	private static class SessionCommonEventBus {
		private final EventBus eventBus;

		public SessionCommonEventBus() {
			eventBus = new EventBus(EventBusIdentifiers.SESSION_COMMON, new EventDispatcher() {
				@Override
				public void dispatch(Object event, Iterator<EventSubscriber> subscribers) {
					SessionCommonEvent scEvent = (SessionCommonEvent) event;
					// 非关键消息：会话事件可重算，关服时允许丢弃（不会丢业务状态）
					SessionRequestLane.submitDroppable(scEvent.session.getSessionIdKey(), new Runnable() {
						@Override
						public void run() {
							while (subscribers.hasNext()) {
								EventSubscriber subscriber = subscribers.next();
								try {
									subscriber.dispatchEvent(scEvent);
								} catch (Throwable t) {
									EngineLogger.defaultLog.error("<SessionCommonEventBus> dispatch event error.", t);
								}
							}
						}
					});
				}
			});
		}
	}

}
