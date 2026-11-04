package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorLog;
import com.zyd.game.actor.pool.ActorMessageLevel;
import com.zyd.game.actor.pool.ActorShutdownDisposition;
import com.zyd.game.actor.pool.ManagedActor;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * 有返回值消息（无状态 actor）。我让结果写进 future，调用方不必轮询。
 *
 * @param message             业务消息体。
 * @param future              对应调用方 future。
 * @param level               入队时固化消息级别，避免后续重复读取。
 * @param shutdownDisposition 关闭阶段处理语义。
 */
public record PendingMessage<R>(
        Supplier<R> message,
        CompletableFuture<R> future,
        ActorMessageLevel level,
        ActorShutdownDisposition shutdownDisposition
) implements PendingItem {

    public PendingMessage(
            Supplier<R> message,
            CompletableFuture<R> future,
            ActorMessageLevel level,
            ActorShutdownDisposition shutdownDisposition
    ) {
        this.message = message;
        this.future = future;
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
            future.complete(message.get());
        } catch (Throwable t) {
            ActorLog.defaultLog.error(
                    "<ActorRuntime> actor message failure, actorId={}, level={}", actorId, level, t);
            future.completeExceptionally(t);
        }
    }

    @Override
    public void fail(String actorId, Throwable cause) {
        future.completeExceptionally(cause);
    }
}
