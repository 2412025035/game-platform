package com.zyd.game.gameserver;

import com.zyd.game.gameserver.monitor.MetricsRuntime;

/**
 * <b>自有引擎</b>（{@code game-platform/engine}）的生命周期适配器：把 {@link InfrastructureBootstrap}
 * 接到 {@code com.zyd.game.engine.api.observer.ServerObserver} 的链内钩子上。
 *
 * <p><b>定位</b>：这是<b>唯一</b>的生命周期适配器 —— 初始化/销毁顺序只写在
 * {@link InfrastructureBootstrap} 里一处，本类只做「钩子 → 基础设施」的映射。
 * {@code engine.yaml} 的 {@code serverObserver.className} 指向本类。
 *
 * <p><b>为什么钩子对应关系要单独说清</b>：写错的表现不是编译失败，而是「基础设施没初始化」——
 * 那会在第一次登录时以 {@code IllegalStateException} 或 NPE 出现，报错点离钩子很远。
 * 引擎有两对钩子：链内的 {@code onServerInit()} / {@code onServerDestroy()}，以及链外的
 * {@code beforeServerStart()} / {@code afterServerStop()}。链内那对排在
 * {@code LifecycleStage.OBSERVER}（配置已加载、扩展与传输尚未启动），与本工程
 * 「基础设施要先于扩展」的假设一致；链外那对覆盖「配置还没加载」与「全部拆完」两个时点。
 * 本类<b>只实现链内那对</b> —— 基础设施要读配置，不能放在链外。
 *
 * <p><b>并发</b>：自有引擎保证四个钩子在 {@code GameServerEngine.mainLock} 之下、互不并发，
 * 与本类无状态的前提一致。
 */
public class EngineServerObserver extends com.zyd.game.engine.api.observer.ServerObserver {

    private final InfrastructureBootstrap bootstrap;

    /** 无参构造：自有引擎的 {@code engine.yaml} 里 {@code serverObserver.className} 指向本类时用它。 */
    public EngineServerObserver() {
        this(new InfrastructureBootstrap());
    }

    /** 用例入口：注入替身。 */
    EngineServerObserver(InfrastructureBootstrap bootstrap) {
        this.bootstrap = bootstrap;
    }

    @Override
    public void onServerInit() {
        bootstrap.init();
    }

    @Override
    public void onServerDestroy() {
        try {
            bootstrap.destroy();
        } finally {
            // 指标出口最后关闭：销毁过程中若还有关闭回调，仍能被采集到。
            MetricsRuntime.closeCurrent();
        }
    }
}
