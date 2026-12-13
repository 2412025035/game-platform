package com.zyd.game.gameserver.crossserver;

import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.gameserver.warzone.EngineLogSink;

/**
 * <b>单路跨服网关扩展</b>：按 {@code -Dcom.zyd.game.crossserver.clientConfigPath} 建立到跨服进程的
 * 连接，并登记到 {@link CrossServerRuntime}（业务与排障命令拿不到扩展实例，静态登记处是唯一取用方式）。
 *
 * <p><b>失败语义</b>：未配置时 {@link CrossServerGateway#startIfConfigured} 自己打一条 INFO；
 * 配置非法 / 启动失败在这里记 ERROR，不挡登录、战区与出站之外的模块。
 *
 * <p><b>destroy</b>：先注销再 close —— 关的过程中业务不该还从 {@link CrossServerRuntime}
 * 拿到一个正在关的网关；关闭异常只记 WARN。
 *
 * <p><b>并发</b>：{@code init()}/{@code destroy()} 在引擎生命周期线程上单次调用。
 */
public final class CrossServerGatewayExtension extends Extension {

    /** 跨服网关；{@code null} = 未配置或启动失败（已记 ERROR）。 */
    private CrossServerGateway gateway;

    /**
     * 引擎按类名反射创建，<b>构造签名必须是 {@code (int id)}</b>：
     * {@code ExtensionManager.createExtensionInstance} 用的是 {@code getDeclaredConstructor(int.class)}。
     */
    public CrossServerGatewayExtension(int id) {
        super(id);
    }

    @Override
    public void init() {
        try {
            CrossServerGateway started = CrossServerGateway.startIfConfigured(new EngineLogSink()).orElse(null);
            if (started == null) {
                return;
            }
            try {
                CrossServerRuntime.install(started);
            } catch (RuntimeException e) {
                // 登记失败（同一用途已经有一个）：把刚建的关掉，否则两条通道各发一份请求，
                // 而调用方只看得到其中一条的结论。
                started.close();
                throw e;
            }
            gateway = started;
        } catch (RuntimeException e) {
            gateway = null;
            EngineLogger.defaultLog.error("<CrossServerGatewayExtension> 跨服网关启动失败，本进程不提供跨服调用"
                    + "（登录与战区不受影响）：{}", e.getMessage(), e);
        }
    }

    @Override
    public void destroy() {
        CrossServerGateway current = gateway;
        gateway = null;
        if (current == null) {
            return;
        }
        // 先注销再关闭：关的过程中业务不该还从这里拿到一个正在关的网关。
        CrossServerRuntime.uninstall(current);
        try {
            current.close();
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<CrossServerGatewayExtension> 关闭跨服网关时出错（继续关闭其它模块）：{}",
                    e.getMessage(), e);
        }
    }
}
