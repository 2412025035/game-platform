package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorAction;
import com.zyd.game.actor.pool.ActorLog;
import com.zyd.game.actor.pool.ActorMessageLevel;
import com.zyd.game.actor.pool.ActorShutdownDisposition;
import com.zyd.game.actor.pool.ManagedActor;

/**
 * 操作型消息（有状态 actor）。我让框架注入实例，业务只写"做什么"。
 *
 * @param action              业务操作体。
 * @param level               入队时固化级别。
 * @param shutdownDisposition 关闭阶段处理语义。
 */
public record PendingActorAction(
        ActorAction<ManagedActor> action,
        ActorMessageLevel level,
        ActorShutdownDisposition shutdownDisposition
) implements PendingItem {

    public PendingActorAction(
            ActorAction<ManagedActor> action,
            ActorMessageLevel level,
            ActorShutdownDisposition shutdownDisposition
    ) {
        this.action = action;
        this.level = ActorMessageLevel.normalize(level);
        this.shutdownDisposition = ActorShutdownDisposition.normalize(shutdownDisposition);
    }

    @Override
    public boolean requiresActor() {
        return true;
    }

    @Override
    public void run(String actorId, ManagedActor actor) {
        try {
            action.run(actor);
        } catch (Throwable t) {
            ActorLog.defaultLog.error(
                    "<ActorRuntime> actor action failure, actorId={}, level={}", actorId, level, t);
        }
    }

    @Override
    public void fail(String actorId, Throwable cause) {
        ActorLog.defaultLog.error(
                "<ActorRuntime> actor action dropped, actorId={}, level={}", actorId, level, cause);
    }
}
