package com.zyd.game.gameserver.user;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.event.Subscribe;
import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.session.SessionCloseEvent;
import com.zyd.game.gameserver.module.activity.ConfigHandshakeListeners;
import com.zyd.game.gameserver.user.mail.MailListeners;
import com.zyd.game.misc.storage.PlatformWriteModes;

/**
 * <b>用户模块扩展</b>：安装用户端口与初始化模块、注册用户 / 配置握手 / 邮箱命令监听器、
 * 订阅会话关闭，关服时拆除用户运行时。
 *
 * <p>战区、跨服网关、归属、物品、邮箱服务、互调、扩容落库已分别迁到各自业务包的 Extension，
 * 本类只保留用户域与进程级命令入口。
 *
 * <p><b>为什么必须最先安装</b>：会话关闭、回包/踢人与登录串行驱动三个端口必须在
 * {@link UserRuntime#install} 初始化用户模块之前就绪，否则定时任务或登录路径可能误用默认实现。
 * 生产 yaml 将本类放在首位；destroy 由引擎逆序执行，因此其它业务扩展先停，本类最后拆用户运行时。
 *
 * <p><b>会话关闭</b>：引擎扫描扩展实例上的 {@link Subscribe} 方法，清理逻辑统一走
 * {@link UserRuntime#onSessionClose}。
 *
 * <p><b>构造签名必须是 {@code (int id)}</b>：引擎反射调用该构造。
 * 本类保留非 final，仅为兼容旧配置中的 {@code runtime.EngineRuntimeExtension} 类名；
 * 新部署应直接使用本类。
 */
public class UserExtension extends Extension {

    private ServerContext serverContext;

    /** 运行时引擎（拿 ExtensionManager 注册监听器）。 */
    private GameServerEngine engine;

    public UserExtension(int id) {
        super(id);
    }

    @Override
    public void setServerContext(ServerContext server) {
        this.serverContext = server;
        if (server instanceof GameServerEngine gameServerEngine) {
            this.engine = gameServerEngine;
        }
        super.setServerContext(server);
    }

    @Override
    public void init() {
        if (serverContext == null || engine == null) {
            throw new IllegalStateException(
                    "<UserExtension> 未拿到引擎上下文，无法安装会话/回包/串行化端口");
        }
        UserRuntime.install(serverContext, engine);
        // 写模式声明必须先于任何仓储构造：仓储构造期的 WriteModeGuard 按它判断。
        PlatformWriteModes.ensureRegistered();
        EngineLogger.defaultLog.info("<UserExtension> user 端口已安装，登录走会话 lane（LocalRegisterDriver）");
        engine.getExtensionManager().addListeners(new UserCommandListeners(serverContext));
        // 客户端配置握手（cmd 90_1_0）：只读配置缓存，不依赖后续业务模块。
        engine.getExtensionManager().addListeners(new ConfigHandshakeListeners(serverContext));
        // 玩家邮箱命令总要注册；邮箱不可用时回 mailDisabled，而不是「cmd 不存在」。
        engine.getExtensionManager().addListeners(new MailListeners(serverContext));
    }

    @Override
    public void destroy() {
        UserRuntime.destroy();
    }

    /** 会话关闭：与外部路径共用 {@link UserRuntime} 的清理逻辑。 */
    @Subscribe
    public void onSessionClose(SessionCloseEvent event) {
        UserRuntime.onSessionClose(event.session, event.reason);
    }
}
