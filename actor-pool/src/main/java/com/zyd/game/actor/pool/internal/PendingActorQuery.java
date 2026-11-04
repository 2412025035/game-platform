package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorLog;
import com.zyd.game.actor.pool.ActorMessageLevel;
import com.zyd.game.actor.pool.ActorQuery;
import com.zyd.game.actor.pool.ActorShutdownDisposition;
import com.zyd.game.actor.pool.ManagedActor;

import java.util.concurrent.CompletableFuture;

/**
 * 查询型消息（有状态 actor）。我让框架注入实例并把结果写进 future。
 * <p>
 * 这里带了一条"状态逃逸"护栏：查询结果如果<b>就是 actor 实例本身</b>，说明业务把状态对象传了出去，
 * 外部线程会绕过串行保护直接改内部属性 —— 记录错误日志（不阻断，因为已经发生）。
 *
 * @param query               业务查询体。
 * @param future              对应调用方 future。
 * @param level               入队时固化级别。
 * @param shutdownDisposition 关闭阶段处理语义。
 */
public record PendingActorQuery<R>(
        ActorQuery<ManagedActor, R> query,
        CompletableFuture<R> future,
        ActorMessageLevel level,
        ActorShutdownDisposition shutdownDisposition
) implements PendingItem {

    public PendingActorQuery(
            ActorQuery<ManagedActor, R> query,
            CompletableFuture<R> future,
            ActorMessageLevel level,
            ActorShutdownDisposition shutdownDisposition
    ) {
        this.query = query;
        this.future = future;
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
            R result = query.apply(actor);
            if (result == actor) {
                ActorLog.defaultLog.error(
                        "<ActorRuntime> actor state escaped through query result, actorId={}, level={}",
                        actorId, level);
            }
            future.complete(result);
        } catch (Throwable t) {
            ActorLog.defaultLog.error(
                    "<ActorRuntime> actor query failure, actorId={}, level={}", actorId, level, t);
            future.completeExceptionally(t);
        }
    }

    @Override
    public void fail(String actorId, Throwable cause) {
        future.completeExceptionally(cause);
    }
}
