package com.zyd.game.crossserver;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import com.zyd.game.actor.ActorKey;
import com.zyd.game.actor.ActorLane;
import com.zyd.game.actor.ActorTypeEntry;

/**
 * 把一次业务处理投递到对应 Actor 上串行执行。
 *
 * <p><b>为什么按 {@code purpose} 一个 module</b>：{@code actor-virtual} 的模块级并发额度是按
 * module 配置的（{@code actor_runtime.xml} 的 {@code <Module>}）。一个热点活动（例如全服砍价）
 * 占满额度时不应该连带另一个活动排队，所以按 purpose 分模块，额度可以分别调。
 *
 * <p><b>默认 ActorKey</b>：{@code ActorKey.of(purpose, "shard", groupIndex)} ——
 * 同一逻辑战区串行、不同战区并行。热点玩法（只有一个组的全服唯一域）由
 * {@link WarZoneUnit#routeActorKey} 覆写成按业务实体拆桶。
 *
 * <p><b>为什么调用方要 {@code join()} 等结果</b>：跨服请求是「一问一答」，业务结果必须回到
 * gRPC 线程再回包。阻塞的是 gRPC 工作线程（不是 Actor 线程），并发上限由 gRPC 线程池决定；
 * 若将来出现「Actor 里再发起同步跨服调用」的嵌套，要改成异步链路（写进 P4 的待办）。
 *
 * <p><b>并发</b>：{@code ActorTypeEntry} 的提交接口本身线程安全。
 */
public final class CrossActorDispatcher extends ActorTypeEntry {

    /** 固定 actorType：新增活动不再新增类型，{@code purpose} 放 variant。 */
    private static final String ACTOR_TYPE = "cross_activity";

    private final String purpose;

    public CrossActorDispatcher(String purpose) {
        // lane 只能由代码声明（配置不能改）：跨服业务是常规业务，可丢性由消息显式声明。
        super(ACTOR_TYPE, ActorLane.NORMAL);
        if (purpose == null || purpose.isBlank()) {
            throw new IllegalArgumentException("purpose 不能为空");
        }
        this.purpose = purpose;
        ensureRegistered();
    }

    public String purpose() {
        return purpose;
    }

    /** 组级 Actor。 */
    public ActorKey shardActor(int groupIndex) {
        return ActorKey.of(ACTOR_TYPE, purpose, groupIndex);
    }

    /** 投递并等待结果。 */
    public <T> T call(ActorKey key, Supplier<T> work) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(work, "work");
        CompletableFuture<T> future = invoke(key, work);
        return future.join();
    }

    /** 关闭本模块的 Actor（宿主关服时调用；重复调用安全）。 */
    public void shutdown() {
        shutdownType();
    }
}
