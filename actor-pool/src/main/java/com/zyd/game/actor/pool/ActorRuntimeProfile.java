package com.zyd.game.actor.pool;

import com.zyd.game.actor.pool.internal.ActorRuntime;

/**
 * Actor runtime 配置档位。我把"档位"做成枚举，是因为每个档位对应一个独立的 runtime 与 XML 节点。
 * <p>
 * 一个档位对应 XML 中的一个节点与一个独立的 {@link ActorRuntime} 实例：
 * - {@link #GLOBAL}：通用业务 runtime，对应 {@code <Global .../>}；
 * - {@link #SWORN}：隔离业务 runtime，对应 {@code <Sworn .../>}，避免热点模块占满全局并发。
 * <p>
 * 模块通过 {@link ModuleActorEntry} 构造函数声明自己所属的档位。
 */
public enum ActorRuntimeProfile {
    /**
     * 全局通用 runtime。我把不特别指定的模块都放这里，避免它们各自起一套线程。
     */
    GLOBAL,
    /**
     * sworn 等热点模块使用的隔离 runtime。我给它单独一档，是为了让热点模块吃满自己的窗口而不影响全局。
     */
    SWORN
}
