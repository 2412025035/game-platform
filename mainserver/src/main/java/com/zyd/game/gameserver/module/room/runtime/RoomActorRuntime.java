package com.zyd.game.gameserver.module.room.runtime;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import com.zyd.game.actor.ActorKey;
import com.zyd.game.actor.ActorLane;
import com.zyd.game.actor.ActorLifecyclePolicy;
import com.zyd.game.actor.ActorLifecyclePreset;
import com.zyd.game.actor.ActorTypeEntry;
import com.zyd.game.misc.room.runtime.RoomManager;

/**
 * <b>房间 actor 入口</b>：<b>一个房间一个 actor</b>，同一房间内严格串行、不同房间并行。
 *
 * <p><b>为什么按房间而不是按玩家</b>：房间的全部状态（座位、阶段、计时器代数）只能由
 * 一个执行点修改；按玩家拆 actor 会让同一房间的多条命令并发改同一份状态。
 * 房间 actor 的 key 是 {@code ActorKey.of(module, "main", roomHash)}，
 * 其中 {@code roomHash} 由房号稳定派生（见 {@link #keyOf(String)}）。
 *
 * <p><b>为什么用 {@code NORMAL} lane</b>：房间任务是常规业务负载，既不是关服时必须优先消费的
 * 关键消息，也不是可随意丢弃的心跳；与用户 actor 同一档位。
 *
 * <p><b>为什么生命周期是 ALWAYS_ALIVE</b>：房间状态的权威副本就在 actor 里，
 * 空闲回收会静默丢掉一桌还没结束的对局。房间解散时由 {@link RoomManager} 显式摘除。
 *
 * <p><b>失败形态</b>：{@code submit*} 在邮箱满 / runtime 关闭时同步抛
 * {@link RejectedExecutionException}；{@link RoomManager} 把它翻成业务错误。
 *
 * <p><b>并发</b>：入口本身无状态，可从任意线程提交。
 */
public final class RoomActorRuntime extends ActorTypeEntry {

    /** actorType：决定入口类、lane 与生命周期。 */
    public static final String MODULE = "room";

    /** variant 段：房间不需要二级分区，固定 {@code main}。 */
    private static final String TYPE = "main";

    private static final AtomicReference<RoomActorRuntime> INSTANCE = new AtomicReference<>();

    private RoomActorRuntime() {
        // 不声明 cap：房间数量由 RoomManager 控制，共享 NORMAL lane 窗口。
        super(MODULE, ActorLane.NORMAL);
    }

    /**
     * 取入口（首次访问时登记）。
     *
     * <p><b>为什么懒加载</b>：构造器会登记模块并读 actor 运行配置；静态字段会在
     * 「谁第一次引用这个类」时就触发配置读取，用例一引用就要求引擎已初始化。
     */
    public static RoomActorRuntime instance() {
        RoomActorRuntime local = INSTANCE.get();
        if (local != null) {
            return local;
        }
        RoomActorRuntime created = new RoomActorRuntime();
        // 并发首次访问时可能有两个实例；登记对同一个类幂等，留下哪个都一样。
        return INSTANCE.compareAndExchange(null, created) == null ? created : INSTANCE.get();
    }

    /**
     * 房号对应的 actor key。
     *
     * <p><b>为什么把房号散列成 long</b>：{@link ActorKey} 的 id 段是 {@code long}，
     * 而房号是 {@code "room-type-12"} 这样的可读串。用 {@link String#hashCode()}
     * 会有碰撞，但碰撞只会让两个房间共享一条队列（变慢，不会错）；
     * 用完整串做 key 则做不到 —— 所以这是有意的取舍。
     *
     * @param roomId 房号
     * @return actor key
     */
    public static ActorKey keyOf(String roomId) {
        if (roomId == null || roomId.isBlank()) {
            throw new IllegalArgumentException("<RoomActorRuntime> roomId 不能为空");
        }
        return ActorKey.of(MODULE, TYPE, roomId.hashCode());
    }

    /**
     * 提交一个房间任务。
     *
     * @param roomId 房号
     * @param task   任务
     * @throws RejectedExecutionException 邮箱满 / runtime 已关闭
     */
    public void submit(String roomId, Runnable task) {
        submit(keyOf(roomId), task);
    }

    /**
     * 在房间 actor 上执行有返回值的任务。
     *
     * <p>邮箱满 / runtime 关闭时返回已失败的 future（不抛）；任务异常兑现到 future。
     * 调用方（{@code RoomExecutor}）据此把拒绝与异常统一成 future 失败。
     *
     * @param roomId 房号
     * @param work   房间任务
     * @param <T>    结果类型
     * @return 结果 future
     */
    public <T> CompletableFuture<T> invoke(String roomId, Supplier<T> work) {
        return invoke(keyOf(roomId), work);
    }

    @Override
    protected ActorLifecyclePolicy mailboxLifecyclePolicyOf(ActorKey actorKey) {
        // 房间状态只能活在 actor 里：空闲回收会丢对局。解散时由 RoomManager 显式摘除。
        return ActorLifecyclePreset.ALWAYS_ALIVE;
    }
}
