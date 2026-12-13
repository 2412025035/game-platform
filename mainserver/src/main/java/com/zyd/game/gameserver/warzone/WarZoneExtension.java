package com.zyd.game.gameserver.warzone;

import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.log.EngineLogger;

/**
 * <b>战区模块扩展</b>：按 {@code -Dcom.zyd.game.warzone.gameConfigPath} 启动战区快照拉取，
 * 并登记到 {@link WarZoneRuntime}。
 *
 * <p><b>失败语义</b>：未配置时 {@link WarZoneGameModule#startIfConfigured} 自己打一条 INFO；
 * 配置非法 / 启动失败在这里记 ERROR，不挡登录与其它模块（本扩展的异常不向引擎抛）。
 *
 * <p><b>destroy</b>：先从 {@link WarZoneRuntime} 注销（管理命令此时看到「未启用」，
 * 不会撞上正在关的客户端），再 close；关闭异常只记 WARN，不挡其它扩展回收。
 *
 * <p><b>并发</b>：{@code init()}/{@code destroy()} 在引擎生命周期线程上单次调用。
 */
public final class WarZoneExtension extends Extension {

    /** 战区模块；{@code null} = 未配置或启动失败（已记 ERROR）。 */
    private WarZoneGameModule module;

    /**
     * 引擎按类名反射创建，<b>构造签名必须是 {@code (int id)}</b>：
     * {@code ExtensionManager.createExtensionInstance} 用的是 {@code getDeclaredConstructor(int.class)}。
     */
    public WarZoneExtension(int id) {
        super(id);
    }

    @Override
    public void init() {
        try {
            WarZoneGameModule started = WarZoneGameModule.startIfConfigured(new EngineLogSink()).orElse(null);
            if (started == null) {
                return;
            }
            try {
                WarZoneRuntime.install(started);
            } catch (RuntimeException e) {
                // 登记失败（进程里已经有一个）：把刚起的这个关掉，否则两个模块各自刷新。
                started.close();
                throw e;
            }
            module = started;
        } catch (RuntimeException e) {
            module = null;
            EngineLogger.defaultLog.error("<WarZoneExtension> 战区模块启动失败，本进程不提供战区（登录不受影响）：{}",
                    e.getMessage(), e);
        }
    }

    @Override
    public void destroy() {
        WarZoneGameModule current = module;
        module = null;
        if (current == null) {
            return;
        }
        // 先注销再关闭：关的过程中管理命令应该看到「未启用」，而不是撞上一个正在关的客户端。
        WarZoneRuntime.uninstall(current);
        try {
            current.close();
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<WarZoneExtension> 关闭战区模块时出错（继续关闭其它模块）：{}",
                    e.getMessage(), e);
        }
    }
}
