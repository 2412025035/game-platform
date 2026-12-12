package com.zyd.game.gameserver.observation;

import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.log.EngineLogger;

/**
 * <b>额度扩容落库扩展</b>：把 actor 观测回调的扩容事件异步批量写进
 * {@code platform_gm.actor_permit_expansion_log}（配置、写入链路与关闭顺序见
 * {@link ActorPermitExpansionLogConfig}）。
 *
 * <p><b>init 顺序无依赖</b>：只依赖 actor 的观测回调，不依赖任何其它运行时，
 * 所以在 {@code extension.yaml} 里排在最后。
 *
 * <p><b>失败语义</b>：{@code init()} 抛出的异常由引擎记成一条 {@code extension init error}
 * 并继续启动 —— 失败方向是「不落库」而非启动失败，影响面是 GM 将看不到扩容记录
 * （不影响调度与玩法）。
 *
 * <p><b>成功日志只有一条</b>：启用的 INFO 已由 {@link ActorPermitExpansionLogConfig#loadConfigured()}
 * 内部打出，本类不重复。
 *
 * <p><b>并发</b>：{@code init()}/{@code destroy()} 在引擎生命周期线程上单次调用。
 */
public final class PermitExpansionLogExtension extends Extension {

    /** 扩容落库（{@code null} = 未配置）；与监听器、连接池同生命周期。 */
    private ActorPermitExpansionLogConfig config;

    /**
     * 引擎按类名反射创建，<b>构造签名必须是 {@code (int id)}</b>：
     * {@code ExtensionManager.createExtensionInstance} 用的是 {@code getDeclaredConstructor(int.class)}。
     */
    public PermitExpansionLogExtension(int id) {
        super(id);
    }

    @Override
    public void init() {
        // 未配置打一条 INFO 说明状态（「没配 GM 库」是可解释状态，不是错误）；
        // 配置错误让它抛：引擎记一条 extension init error 并继续启动，登录与玩法不受影响。
        config = ActorPermitExpansionLogConfig.loadConfigured().orElse(null);
        if (config == null) {
            EngineLogger.defaultLog.info("<PermitExpansionLogExtension> 扩容落库未启用（未配置 -D{}）",
                    ActorPermitExpansionLogConfig.CONFIG_PATH_PROPERTY);
        }
    }

    @Override
    public void destroy() {
        ActorPermitExpansionLogConfig owned = config;
        config = null;
        if (owned != null) {
            // close() 先注销监听器、再关写入器、最后关池；异常交给引擎记日志，不挡其它扩展关闭。
            owned.close();
        }
    }
}
