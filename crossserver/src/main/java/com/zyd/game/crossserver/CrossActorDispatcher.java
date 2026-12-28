package com.zyd.game.crossserver;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import com.zyd.game.actor.ActorKey;
import com.zyd.game.actor.ActorLane;
import com.zyd.game.actor.ActorTypeEntry;

/**
 * 把一次业务处理投递到对应 Actor 上串行执行。
 *
 * <p><b>actorType 固定为 {@code cross_activity}</b>：{@code purpose} 只放在 variant 中做业务分类，
 * 不参与 lane、路由或 cap 决策。所有活动共享 {@code NORMAL} lane，新增 purpose 不需要新增配置；
 * 若某个活动需要独立的爆炸半径，应拆成独立 actorType，而不是按动态 purpose 建类型。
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

    /** 同步等待 Actor 的默认上限，禁止无界 join。 */
    public static final long DEFAULT_CALL_TIMEOUT_MS = 10_000L;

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

    /**
     * 投递并等待结果（阻塞）。
     *
     * <p>只应在虚拟线程上调用（gRPC handler / 虚拟线程任务）；平台线程调用会占住载体，
     * 需要非阻塞时改用 {@link #invokeAsync(ActorKey, Supplier)}。
     */
    public <T> T call(ActorKey key, Supplier<T> work) {
        return call(key, work, DEFAULT_CALL_TIMEOUT_MS);
    }

    /** 带显式超时的同步等待；超时兑现为可诊断的 future 失败。 */
    public <T> T call(ActorKey key, Supplier<T> work, long timeoutMs) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(work, "work");
        if (timeoutMs <= 0) {
            throw new IllegalArgumentException("timeoutMs 必须为正：" + timeoutMs);
        }
        CompletableFuture<T> future = invoke(key, work);
        return future.orTimeout(timeoutMs, TimeUnit.MILLISECONDS).join();
    }

    /**
     * 投递并返回 future（不阻塞）。
     *
     * <p>邮箱满 / runtime 关闭时返回已失败的 future；任务异常兑现到 future。
     *
     * @param key  actor key
     * @param work 任务
     * @return 结果 future
     */
    public <T> CompletableFuture<T> invokeAsync(ActorKey key, Supplier<T> work) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(work, "work");
        return super.invoke(key, work);
    }

    /** 关闭本模块的 Actor（宿主关服时调用；重复调用安全）。 */
    public void shutdown() {
        shutdownType();
    }
}
