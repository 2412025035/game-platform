package com.zyd.game.gameserver.user;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.gameserver.compat.EnginePbResponseSender;
import com.zyd.game.gameserver.compat.EngineSessionCloser;
import com.zyd.game.gameserver.user.login.AbstractLoginRegistrar;

/**
 * <b>user 模块的装配入口</b>：装三个端口、初始化/销毁模块、处理会话关闭。
 *
 * <p><b>定位</b>：这是 {@code user} 包<b>对外</b>的唯一装配面。引擎侧的扩展
 * （{@code com.zyd.game.gameserver.runtime.EngineRuntimeExtension}）只调这里，
 * 不直接碰 {@code UserHandler} / {@code UserModuleLifecycle} 这些包内实现 ——
 * 那些类型保持包内可见，正是为了让「谁可以动 user 的内部」有个边界。
 *
 * <p><b>为什么需要这一层</b>（2026-11-09）：引擎扩展原先叫 {@code EngineUserExtension} 且放在
 * {@code user} 包里，但它后来还要起战区模块与跨服网关 —— 那是<b>引擎级</b>的组合根，不该藏在
 * 某个业务模块的包下。拆分之后：扩展在 {@code runtime}，user 侧只留「装什么、怎么装」。
 *
 * <p><b>顺序不能换</b>：三个端口必须<b>先</b>装好再初始化模块 ——
 * 否则 {@code UserManager} 的定时任务或登录路径可能在装好之前就用到默认的外部实现。
 *
 * <p><b>并发</b>：只在引擎生命周期线程上调用一次；本类不持有状态。
 */
public final class UserRuntime {

    private UserRuntime() {
    }

    /**
     * 装三个端口并初始化 user 模块。
     *
     * @param serverContext 引擎上下文（回包与 lane 驱动从这里取）
     * @param engine        运行时引擎（关会话要拿 {@code TransportManager}）
     */
    public static void install(ServerContext serverContext, GameServerEngine engine) {
        UserHandler.instance.setSessionCloser(EngineSessionCloser.of(engine.getTransportManager()));
        UserHandler.instance.setPbResponseSender(EnginePbResponseSender.of(serverContext));
        UserHandler.instance.useLaneLoginDriver(serverContext.sessionRequestExecutor());
        UserModuleLifecycle.init();
    }

    /** 销毁 user 模块（关服路径；与 {@link #install} 成对）。 */
    public static void destroy() {
        UserModuleLifecycle.destroy();
    }

    /**
     * 会话关闭：与外部路径共用 {@link AbstractLoginRegistrar#doCloseIOSession}。
     *
     * <p>拿到的会话<b>就是</b>引擎自己的 {@code SessionImpl}（不是适配器），所以业务侧的
     * {@code getPropValue(User.class)} 能直接取到登录时绑上去的 {@code User}。
     */
    public static void onSessionClose(Session session, String reason) {
        AbstractLoginRegistrar.doCloseIOSession(session, reason);
    }
}
