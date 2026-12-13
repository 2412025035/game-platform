package com.zyd.game.gameserver.crossserver;

import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.gameserver.warzone.EngineLogSink;

/**
 * <b>多路跨服网关扩展</b>：按承载方案路由到多个跨服进程，并登记到 {@link CrossServerRouterRuntime}。
 *
 * <p><b>与单路网关的关系</b>：两者配置独立、可同时存在；本扩展启动失败时业务只能走旧的单路网关
 * （若单路也没配，则跨服调用不可用）。
 *
 * <p><b>失败语义</b>：未配置时 {@link CrossServerRouterGateway#startIfConfigured} 自己打一条 INFO；
 * 配置非法 / 启动失败在这里记 ERROR，不挡登录与其它模块。
 *
 * <p><b>destroy</b>：先注销再 close；关闭异常只记 WARN，不挡其它扩展回收。
 *
 * <p><b>并发</b>：{@code init()}/{@code destroy()} 在引擎生命周期线程上单次调用。
 */
public final class CrossServerRouterGatewayExtension extends Extension {

    /** 多路跨服网关；{@code null} = 未配置或启动失败（已记 ERROR）。 */
    private CrossServerRouterGateway gateway;

    /**
     * 引擎按类名反射创建，<b>构造签名必须是 {@code (int id)}</b>：
     * {@code ExtensionManager.createExtensionInstance} 用的是 {@code getDeclaredConstructor(int.class)}。
     */
    public CrossServerRouterGatewayExtension(int id) {
        super(id);
    }

    @Override
    public void init() {
        try {
            CrossServerRouterGateway started = CrossServerRouterGateway.startIfConfigured(new EngineLogSink())
                    .orElse(null);
            if (started == null) {
                return;
            }
            try {
                CrossServerRouterRuntime.install(started);
            } catch (RuntimeException e) {
                started.close();
                throw e;
            }
            gateway = started;
        } catch (RuntimeException e) {
            gateway = null;
            EngineLogger.defaultLog.error("<CrossServerRouterGatewayExtension> 多路跨服网关启动失败，"
                    + "业务只能走旧的单路网关（若也没配则跨服调用不可用）：{}", e.getMessage(), e);
        }
    }

    @Override
    public void destroy() {
        CrossServerRouterGateway current = gateway;
        gateway = null;
        if (current == null) {
            return;
        }
        // 先注销再关闭：关的过程中业务不该拿到一个正在关的网关。
        CrossServerRouterRuntime.uninstall(current);
        try {
            current.close();
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<CrossServerRouterGatewayExtension> 关闭多路跨服网关时出错"
                    + "（继续关闭其它模块）：{}", e.getMessage(), e);
        }
    }
}
