package com.zyd.game.engine.handler.admin;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.event.EventBus;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.config.EngineConfig;
import com.zyd.game.engine.handler.ResourceReloadReport;

/**
 * 管理命令需要引擎做的五件事（<b>窄视图</b>，backlog 第 15 条第四片，2026-12-08）。
 *
 * <p>
 * <b>为什么要有它</b>：{@link AdminMessageHandler} 过去直接持有 {@code GameServerEngine}，
 * 而它真正用到的只有下面五项（`grep 'engine\.'` 的全部命中）。持有整个引擎的代价是
 * 用例必须先 {@code new GameServerEngine()} + {@code getConfig().execute()}，
 * 于是"凭据与 IP 白名单怎么判"这类纯判定被迫与引擎启动耦合在一起
 * （见 {@code AdminMessageHandlerTest} 改造前后）。
 *
 * <p>
 * <b>为什么不直接复用 {@code GameServerEngine} 的现有方法</b>：
 * {@code closeSession} / {@code reloadResources} 在引擎上是
 * {@code getTransportManager().closeSessionAsyn(...)} / {@code getMessageHandlerFactory().reload()}
 * 两段取链，接口若照抄会把 {@code transport} 与 {@code handler} 的具体类型带进来；
 * 而管理命令要的语义是"关一条会话"、"重载一次资源"，不是"我要一个传输管理器"。
 * 所以这里只声明<b>动作</b>，取链留在 {@link #of(GameServerEngine)} 这一个地方。
 *
 * <p>
 * 并发约定：实现方的方法可以从会话 actor 线程（管理命令执行处）调用；
 * {@code GameServerEngine} 上被转调的五个方法都是线程安全的。
 */
public interface AdminRuntimeView {

    /** 运行时配置：构造期读 {@code admin} 段，{@code reload_ip_*} 时重读 IP 名单文件。 */
    EngineConfig getConfig();

    /** 会话公共事件总线：未知管理命令按事件抛出去，由业务扩展订阅。 */
    EventBus getSessionCommonEventBus();

    /**
     * 异步关闭一条会话（延迟 {@code delayMS} 毫秒）。
     *
     * @param identifier 目标会话（管理员凭据不合法时就是"踢掉它"）
     * @param reason     关闭原因，写进 {@code SessionCloseEvent}
     */
    void closeSession(SessionIdentifier identifier, String reason, int delayMS);

    /** 重载全部处理器的协议资源；返回值带"参与个数 + 失败明细"。 */
    ResourceReloadReport reloadResources();

    /** 触发关服（异步，不阻塞调用方；管理命令要先把应答写出去）。 */
    void shutdown();

    /**
     * 生产实现：把五项动作接到 {@code GameServerEngine} 上。
     * <p>
     * <b>唯一一处</b>知道"关会话 = {@code getTransportManager().closeSessionAsyn(...)}"、
     * "重载 = {@code getMessageHandlerFactory().reload()}" 的地方。
     * 之所以做成静态工厂而不是让引擎 {@code implements AdminRuntimeView}：这样不扩大引擎门面的公开 API
     * （{@code getSessionCommonEventBus()} 之类的新方法一旦公开，就得当成对外契约维护）。
     */
    static AdminRuntimeView of(GameServerEngine server) {
        return new AdminRuntimeView() {
            @Override
            public EngineConfig getConfig() {
                return server.getConfig();
            }

            @Override
            public EventBus getSessionCommonEventBus() {
                return server.getEventBusProvider().getSessionCommonEventBus();
            }

            @Override
            public void closeSession(SessionIdentifier identifier, String reason, int delayMS) {
                server.getTransportManager().closeSessionAsyn(identifier, reason, delayMS);
            }

            @Override
            public ResourceReloadReport reloadResources() {
                return server.getMessageHandlerFactory().reload();
            }

            @Override
            public void shutdown() {
                server.shutdown();
            }
        };
    }
}
