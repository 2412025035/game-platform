package com.zyd.game.gameserver.runtime;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.event.Subscribe;
import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.session.SessionCloseEvent;
import com.zyd.game.gameserver.crossserver.CrossServerGateway;
import com.zyd.game.gameserver.crossserver.CrossServerRuntime;
import com.zyd.game.gameserver.crossserver.CrossServerRouterGateway;
import com.zyd.game.gameserver.crossserver.CrossServerRouterRuntime;
import com.zyd.game.gameserver.module.activity.ConfigHandshakeListeners;
import com.zyd.game.gameserver.user.UserCommandListeners;
import com.zyd.game.gameserver.user.UserRuntime;
import com.zyd.game.gameserver.user.mail.MailListeners;
import com.zyd.game.gameserver.warzone.EngineLogSink;
import com.zyd.game.gameserver.warzone.WarZoneGameModule;
import com.zyd.game.gameserver.warzone.WarZoneRuntime;
import com.zyd.game.misc.storage.PlatformWriteModes;

/**
 * <b>自有引擎上的进程级组合根</b>：装 user 端口与命令、起战区模块与跨服网关，
 * 关服时逆序拆掉。归属、物品库、邮箱、互调、扩容落库已分别迁到各自业务包的 Extension。
 *
 * <p><b>它做的五件事</b>：
 * <ol>
 *   <li><b>装 user 端口并初始化模块</b>（{@link UserRuntime#install}）：三个端口（关会话 / 回包与踢人 /
 *       登录串行驱动）必须在模块初始化之前装好 —— 否则 {@code UserManager} 的定时任务或登录路径
 *       可能在装好之前就用到默认的外部实现；</li>
 *   <li><b>注册用户命令监听器</b>（{@link UserCommandListeners}）：四条命令的实现在 {@code user} 包里
 *       （要用包内类型），这里只通过引擎的 {@code addListeners} 把它们登记到分发器；</li>
 *   <li><b>起战区模块</b>（{@link WarZoneGameModule}）：把发布侧的快照拉进本地缓存；</li>
 *   <li><b>起跨服网关</b>（{@link CrossServerGateway}）：持有到跨服进程的连接，并登记到
 *       {@link CrossServerRuntime} —— 业务与排障命令拿不到本扩展实例（{@code ServerContext} 没有
 *       「按类型取扩展」），登记处是它们唯一的取用方式；</li>
 * </ol>
 *
 * <p><b>为什么这三个可选模块「失败只记 ERROR、不打断启动」</b>：本扩展的 {@code init()} 一旦抛异常，
 * 引擎会记 {@code extension init error} 并<b>继续</b>启动 —— 而 user 端口与初始化此时已经做完。
 * 也就是说「抛」既不能让进程起不来，又会让人以为问题在 user 模块。所以显式 catch 并记 ERROR：
 * 登录不受影响，日志里能一眼看到是哪个模块没起来。
 *
 * <p><b>本类内部启动顺序与关闭顺序相反</b>：user → 战区 → 跨服；
 * 关闭是 跨服 → 战区 → user。归属 / 物品 / 邮箱 / 互调由各自扩展负责，按 yaml 逆序更早关闭。
 * 反过来的话，刷新线程 / 网关可能在依赖已经拆掉之后还跑一轮。
 *
 * <p><b>会话关闭</b>：{@code @Subscribe} 方法必须在本类（引擎只扫描扩展实例上的订阅），
 * 但清理逻辑在 {@link UserRuntime#onSessionClose}（与外部路径共用同一份）。
 *
 * <p><b>构造签名必须是 {@code (int id)}</b>：引擎用 {@code getDeclaredConstructor(int.class)} 反射创建扩展
 * （2026-10-30 实测；{@code extension.yaml} 里那句「无参构造」是错的）。
 *
 * <p><b>并发</b>：{@code init()}/{@code destroy()} 在引擎生命周期线程上单次调用；
 * 订阅方法在会话 lane 上按会话串行执行。本类只在生命周期线程上写字段。
 */
public final class EngineRuntimeExtension extends Extension {

    private ServerContext serverContext;

    /** 运行时引擎（拿 {@code ExtensionManager} 与 {@code TransportManager} 用）。 */
    private GameServerEngine engine;

    /**
     * 战区模块；{@code null} = 未配置（{@code -Dcom.zyd.game.warzone.gameConfigPath} 没设）
     * 或启动失败（已记 ERROR）。
     */
    private WarZoneGameModule warZoneModule;

    /**
     * 跨服网关；{@code null} = 未配置（{@code -Dcom.zyd.game.crossserver.clientConfigPath} 没设）
     * 或启动失败（已记 ERROR）。
     */
    private CrossServerGateway crossServerGateway;

    /** 多路跨服网关（按承载方案路由；{@code null} = 未配置 {@code -D...routerConfigPath}）。 */
    private CrossServerRouterGateway crossServerRouterGateway;

    public EngineRuntimeExtension(int id) {
        super(id);
    }

    @Override
    public void setServerContext(ServerContext server) {
        this.serverContext = server;
        if (server instanceof GameServerEngine) {
            this.engine = (GameServerEngine) server;
        }
        super.setServerContext(server);
    }

    @Override
    public void init() {
        if (serverContext == null || engine == null) {
            // 明确失败而不是「少装一个端口继续跑」：少装端口的现象是登录回包发不出去、
            // 而日志里一切正常，比启动期失败难查得多。
            throw new IllegalStateException(
                    "<EngineRuntimeExtension> 未拿到引擎上下文，无法安装会话/回包/串行化端口");
        }
        UserRuntime.install(serverContext, engine);
        // 写模式声明必须先于任何仓储构造：仓储的构造期自检（WriteModeGuard）按它判断。
        PlatformWriteModes.ensureRegistered();
        EngineLogger.defaultLog.info("<EngineRuntimeExtension> user 端口已安装，登录走会话 lane（LocalRegisterDriver）");
        engine.getExtensionManager().addListeners(new UserCommandListeners(serverContext));
        // 客户端配置握手（cmd 90_1_0）：热更链路第 3 步的服务端侧。注册在 user 之后、战区之前 ——
        // 它只读配置缓存，不依赖任何业务模块；漏注册的表现是客户端发握手收不到回包（而不是报错）。
        engine.getExtensionManager().addListeners(new ConfigHandshakeListeners(serverContext));
        // 玩家邮箱（cmd 90_2_*）：三条命令总要注册 —— 邮箱不可用时要回 status=mailDisabled，
        // 而不是让引擎报「cmd 映射不存在」（那看起来像配置错误，实际只是没配库）。
        engine.getExtensionManager().addListeners(new MailListeners(serverContext));
        startWarZoneModule();
        startCrossServerGateway();
        startCrossServerRouterGateway();
    }

    @Override
    public void destroy() {
        // 归属、互调、邮箱与物品扩展都按 yaml 逆序先于本类关闭；这里继续拆跨服与战区，最后拆 user 模块。
        stopCrossServerRouterGateway();
        stopCrossServerGateway();
        stopWarZoneModule();
        UserRuntime.destroy();
    }

    /** 会话关闭：交给 {@code UserRuntime}；登录侧的状态清理见 {@code AbstractLoginRegistrar#doCloseIOSession}。 */
    @Subscribe
    public void onSessionClose(SessionCloseEvent event) {
        UserRuntime.onSessionClose(event.session, event.reason);
    }

    /** 战区模块；{@code null} = 未配置或启动失败。业务侧用它读本地快照。 */
    public WarZoneGameModule warZoneModule() {
        return warZoneModule;
    }

    /** 跨服网关；{@code null} = 未配置或启动失败。业务侧用它发跨服请求。 */
    public CrossServerGateway crossServerGateway() {
        return crossServerGateway;
    }

    private void startWarZoneModule() {
        try {
            WarZoneGameModule module = WarZoneGameModule.startIfConfigured(new EngineLogSink()).orElse(null);
            if (module == null) {
                return;
            }
            try {
                WarZoneRuntime.install(module);
            } catch (RuntimeException e) {
                // 登记失败（进程里已经有一个）：把刚起的这个关掉，否则两个模块各自刷新。
                module.close();
                throw e;
            }
            warZoneModule = module;
        } catch (RuntimeException e) {
            warZoneModule = null;
            EngineLogger.defaultLog.error("<EngineRuntimeExtension> 战区模块启动失败，本进程不提供战区（登录不受影响）：{}",
                    e.getMessage(), e);
        }
    }

    private void stopWarZoneModule() {
        WarZoneGameModule current = warZoneModule;
        warZoneModule = null;
        if (current == null) {
            return;
        }
        // 先注销再关闭：关的过程中管理命令应该看到「未启用」，而不是撞上一个正在关的客户端。
        WarZoneRuntime.uninstall(current);
        try {
            current.close();
        } catch (RuntimeException e) {
            // 关服路径上不能因为战区抛异常打断后面的回收。
            EngineLogger.defaultLog.warn("<EngineRuntimeExtension> 关闭战区模块时出错（继续关闭其它模块）：{}",
                    e.getMessage(), e);
        }
    }

    private void startCrossServerRouterGateway() {
        try {
            CrossServerRouterGateway gateway = CrossServerRouterGateway.startIfConfigured(new EngineLogSink())
                    .orElse(null);
            if (gateway == null) {
                return;
            }
            try {
                CrossServerRouterRuntime.install(gateway);
            } catch (RuntimeException e) {
                gateway.close();
                throw e;
            }
            crossServerRouterGateway = gateway;
        } catch (RuntimeException e) {
            crossServerRouterGateway = null;
            // 配了却起不来是不是致命：与旧网关同口径 —— 记 ERROR，登录与战区不受影响。
            EngineLogger.defaultLog.error("<EngineRuntimeExtension> 多路跨服网关启动失败，业务只能走旧的单路网关"
                    + "（若也没配则跨服调用不可用）：{}", e.getMessage(), e);
        }
    }

    private void stopCrossServerRouterGateway() {
        CrossServerRouterGateway current = crossServerRouterGateway;
        crossServerRouterGateway = null;
        if (current == null) {
            return;
        }
        // 先注销再关闭：关的过程中业务不该拿到一个正在关的网关。
        CrossServerRouterRuntime.uninstall(current);
        try {
            current.close();
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<EngineRuntimeExtension> 关闭多路跨服网关时出错（继续关闭其它模块）：{}",
                    e.getMessage(), e);
        }
    }

    private void startCrossServerGateway() {
        try {
            CrossServerGateway gateway = CrossServerGateway.startIfConfigured(new EngineLogSink()).orElse(null);
            if (gateway == null) {
                return;
            }
            try {
                CrossServerRuntime.install(gateway);
            } catch (RuntimeException e) {
                // 登记失败（同一用途已经有一个）：把刚建的关掉，否则两条通道各发一份请求，
                // 而调用方只看得到其中一条的结论。
                gateway.close();
                throw e;
            }
            crossServerGateway = gateway;
        } catch (RuntimeException e) {
            crossServerGateway = null;
            EngineLogger.defaultLog.error("<EngineRuntimeExtension> 跨服网关启动失败，本进程不提供跨服调用"
                    + "（登录与战区不受影响）：{}", e.getMessage(), e);
        }
    }

    private void stopCrossServerGateway() {
        CrossServerGateway current = crossServerGateway;
        crossServerGateway = null;
        if (current == null) {
            return;
        }
        // 先注销再关闭：关的过程中业务不该还从这里拿到一个正在关的网关。
        CrossServerRuntime.uninstall(current);
        try {
            current.close();
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<EngineRuntimeExtension> 关闭跨服网关时出错（继续关闭其它模块）：{}",
                    e.getMessage(), e);
        }
    }

}
