package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorLog;
import com.zyd.game.actor.pool.ActorMessageLevel;
import com.zyd.game.actor.pool.ActorShutdownDisposition;
import com.zyd.game.actor.pool.ManagedActor;

/**
 * 无返回值任务（无状态 actor）。我把它与"有状态操作"分成两个类型，好让邮箱循环不必判 null actor。
 *
 * @param task                无返回值任务体。
 * @param level               入队时固化任务级别。
 * @param shutdownDisposition 关闭阶段处理语义。
 */
public record PendingTask(
        Runnable task,
        ActorMessageLevel level,
        ActorShutdownDisposition shutdownDisposition
) implements PendingItem {

    public PendingTask(Runnable task, ActorMessageLevel level, ActorShutdownDisposition shutdownDisposition) {
        this.task = task;
        this.level = ActorMessageLevel.normalize(level);
        this.shutdownDisposition = ActorShutdownDisposition.normalize(shutdownDisposition);
    }

    @Override
    public boolean requiresActor() {
        return false;
    }

    @Override
    public void run(String actorId, ManagedActor actor) {
        try {
            task.run();
        } catch (Throwable t) {
            ActorLog.defaultLog.error("<ActorRuntime> actor task failure, actorId={}, level={}", actorId, level, t);
        }
    }

    @Override
    public void fail(String actorId, Throwable cause) {
        ActorLog.defaultLog.error("<ActorRuntime> actor task dropped, actorId={}, level={}", actorId, level, cause);
    }
}
