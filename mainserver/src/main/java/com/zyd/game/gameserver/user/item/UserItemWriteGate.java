package com.zyd.game.gameserver.user.item;

import java.util.Objects;
import java.util.OptionalInt;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import com.zyd.game.gameserver.constant.ResultConst;
import com.zyd.game.gameserver.user.UserSerialDispatch;
import com.zyd.game.gameserver.user.UserService;
import com.zyd.game.gameserver.zone.ZoneService;
import com.zyd.game.gameserver.zone.placement.PlacementDecision;
import com.zyd.game.gameserver.zone.placement.PlacementRuntime;

/**
 * <b>同一用户的物品写入串行化闸门</b>：在线投给用户 Actor，离线按 userId 加锁。
 *
 * <h2>为什么需要它</h2>
 * 物品写路径（判重 → 余额 → 流水 → 命令记录）要求「同一用户只有一个写者」。
 * 互调入口 {@code user.item.grant} 是多线程进来的（GM 可以有多个操作员、多台 GM），
 * 两个并发写会各自读到旧余额：上限被打破（多发），或者两条命令互相覆盖。
 *
 * <h2>两条路径与判据</h2>
 * <ul>
 *   <li><b>在线</b>：投给该用户自己的 Actor（{@link UserSerialDispatch}，按 userId 串行），
 *       本线程<b>等它执行完</b>再把结果带回去 —— RPC 需要同步应答，不能「入队即返回」；</li>
 *   <li><b>离线</b>：按 userId 取锁，在调用线程上执行。离线用户没有 Actor 可投，
 *       而 {@link UserSerialDispatch} 对离线用户会返回失败码（它的回落要求「此刻有会话」）。</li>
 * </ul>
 * 判据是<b>调用时刻</b>的在线状态，不是「有没有 Actor 对象」：给离线用户凭空建一个 Actor
 * 会造出第二个执行点（登录后会话 Actor 与它并存），那正是要避免的事。
 *
 * <p><b>「在线但 Actor 收不下」不回退成就地执行</b>：邮箱满或 runtime 正在关闭时，
 * 该用户可能还有排在 Actor 里的写 —— 就地执行会与它并发，而这正是闸门要防的事。
 * 这种情况报「忙」（{@link ItemWriteUnknownException}），让调用方按原身份重试。
 *
 * <h2>为什么锁是分片的</h2>
 * 一个进程可能有几万在线用户，逐用户一把 {@code ReentrantLock} 要么泄漏（没人回收）、
 * 要么要引用计数（回收时可能有人正等着）。这里用 256 把锁按 userId 哈希取模：
 * <b>同一用户一定同一把</b>（正确性），不同用户偶发撞同一把只会多等一会儿（代价可测）。
 * 分片数改动只影响争用，不影响正确性。
 *
 * <h2>超时为什么必须抛「未知」而不是「失败」</h2>
 * 投出去的工作可能在超时之后才执行完。说成「没执行」会让调用方换一个新 id 重发，
 * 于是同一笔奖励发两次。所以超时抛 {@link ItemWriteUnknownException}，
 * 由上层（互调 → GM）一路记成「未定案」。
 *
 * <h2>它不解决什么</h2>
 * <ul>
 *   <li><b>跨进程</b>：两个进程同时写同一用户（切服/移交）不在这里处理 —— 那要先夺权
 *       （踢下线/关登录/清缓存），见 {@code reliable-delivery-design-2026-11-24.md} §3.2.4 ④；</li>
 *   <li><b>登录与写的竞态</b>：登录本身不改物品余额（物品还没进用户内存），所以「写进行到一半
 *       用户上线」不会产生第二个写者；这条前提在物品接入用户生命周期时要重新核对。</li>
 * </ul>
 *
 * <h2>排空刷库屏障</h2>
 * 每个 {@link #call} 全程持有 {@link #DRAIN_BARRIER} 的读锁；切主排空在刷库前通过
 * {@link #runInDrainBarrier(Runnable)} 取得写锁，等待已通过归属检查、仍在 Actor/离线锁里执行的在途写全部结束，
 * 并阻止新的写调用在刷库期间插入。配合 DRAINING 状态下的归属拒绝，保证上报 FLUSHED 后不会再有本机写落缓存。
 *
 * <p><b>并发</b>：无状态（锁是静态分片），可被任意线程调用；同一 userId 的并发调用会被串行化。
 */
public final class UserItemWriteGate {

    /** 等 Actor 执行完 / 等离线锁的上限。 */
    public static final long DEFAULT_WAIT_MS = 1_500L;

    /**
     * 在线状态在「检查 → 投递 → 拿锁」之间反复变化时的重试次数。
     *
     * <p>正常只会切换一次（检查时在线、投递前掉线）。给 3 次是为了不把「用户刚好在这一瞬间
     * 上下线」变成一笔失败；超过就报未知，让人按原身份重查。
     */
    private static final int MAX_ATTEMPTS = 3;

    /** 锁分片数（2 的幂，取模用位与）。 */
    private static final int STRIPES = 256;

    private static final ReentrantLock[] LOCKS = new ReentrantLock[STRIPES];

    /** 写路径全程持读锁；排空刷库持写锁，等待在途写结束后再执行。公平锁避免写屏障饿死。 */
    private static final ReentrantReadWriteLock DRAIN_BARRIER = new ReentrantReadWriteLock(true);

    static {
        for (int i = 0; i < STRIPES; i++) {
            LOCKS[i] = new ReentrantLock();
        }
    }

    /**
     * 在排空刷库屏障内执行（独占：等所有在途 {@link #call} 结束后才运行，期间新的写调用等待）。
     * 用在切主排空的 flush 动作里，保证刷库与上报 FLUSHED 不会与在途写重叠。
     */
    public static void runInDrainBarrier(Runnable action) {
        Objects.requireNonNull(action, "action");
        Lock write = DRAIN_BARRIER.writeLock();
        write.lock();
        try {
            action.run();
        } finally {
            write.unlock();
        }
    }

    /** 生产实例：在线判定走 {@link UserService}，投递走 {@link UserSerialDispatch}。 */
    public static final UserItemWriteGate DEFAULT = new UserItemWriteGate(
            userId -> UserService.instance.isOnline(userId),
            UserSerialDispatch::post,
            DEFAULT_WAIT_MS,
            UserItemWriteGate::placementDecision);

    /** 是否在线（只用于判定走哪条路）。 */
    public interface OnlineCheck {
        boolean isOnline(long userId);
    }

    /** 归属判定：回答「这个用户所在单元现在能不能写」。 */
    public interface OwnershipCheck {
        PlacementDecision check(long userId);
    }

    /** 投递到该用户的串行上下文（{@code SUCCESS} = 已入队）。 */
    public interface SerialDispatcher {
        ResultConst post(long userId, Runnable work);
    }

    /** 在串行上下文里执行的动作（不声明受检异常：物品写路径不抛 checked）。 */
    public interface Action<T> {
        T run();
    }

    private final OnlineCheck onlineCheck;

    private final SerialDispatcher dispatcher;

    private final long waitMs;

    private final OwnershipCheck ownershipCheck;

    /** 用例入口：注入在线判定、投递与超时，让「在线/离线/超时」三条路都能被确定性地测到。 */
    UserItemWriteGate(OnlineCheck onlineCheck, SerialDispatcher dispatcher, long waitMs) {
        this(onlineCheck, dispatcher, waitMs, userId -> PlacementDecision.ALLOW);
    }

    /** 用例入口：额外注入归属判定，让「排空拒绝 / 失权拒绝」两条路也能被确定性地测到。 */
    UserItemWriteGate(OnlineCheck onlineCheck, SerialDispatcher dispatcher, long waitMs,
                      OwnershipCheck ownershipCheck) {
        if (onlineCheck == null || dispatcher == null) {
            throw new IllegalArgumentException("onlineCheck / dispatcher 不能为 null");
        }
        if (waitMs <= 0) {
            throw new IllegalArgumentException("waitMs 必须为正：" + waitMs);
        }
        this.onlineCheck = onlineCheck;
        this.dispatcher = dispatcher;
        this.waitMs = waitMs;
        this.ownershipCheck = Objects.requireNonNull(ownershipCheck, "ownershipCheck");
    }

    /**
     * 在该用户的串行上下文里执行一次写入。
     *
     * @param userId 用户
     * @param action 写入动作
     * @return 动作的返回值
     * @throws ItemWriteUnknownException 结果未知（超时/中断/锁等待超时/在线状态反复变化）——
     *                                   <b>可能已经执行</b>，调用方要按原身份重查
     * @throws ItemWriteRejectedException 归属层拒绝（排空中/已失权）—— <b>确定没有执行</b>；
     *                                   {@code MIGRATING} 可等切主后按原 commandId 重试，
     *                                   {@code NOT_OWNER} 要先改路由
     */
    public <T> T call(long userId, Action<T> action) {
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正：" + userId);
        }
        if (action == null) {
            throw new IllegalArgumentException("action 不能为 null");
        }
        Lock read = DRAIN_BARRIER.readLock();
        read.lock();
        try {
            return callSerialized(userId, action);
        } finally {
            read.unlock();
        }
    }

    private <T> T callSerialized(long userId, Action<T> action) {
        PlacementDecision decision = ownershipCheck.check(userId);
        if (decision == PlacementDecision.MIGRATING) {
            throw new ItemWriteRejectedException(ItemWriteRejectedException.REASON_MIGRATING,
                    "用户 " + userId + " 所在单元正在排空/切换（DRAINING/FLUSHED）：本次没有写入，"
                            + "等切主完成后按原 commandId 重试");
        }
        if (decision == PlacementDecision.NOT_OWNER) {
            throw new ItemWriteRejectedException(ItemWriteRejectedException.REASON_NOT_OWNER,
                    "用户 " + userId + " 所在单元不由本进程持有（FENCED/归属在别的节点）：本次没有写入，"
                            + "不要重试原命令，先修路由/等切主");
        }
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            if (onlineCheck.isOnline(userId)) {
                Dispatch<T> dispatch = dispatchAndWait(userId, action);
                if (dispatch.dispatched()) {
                    return dispatch.value();
                }
                // 投不出去有两种原因，必须分开：
                //   ① 刚好掉线（会话结束）→ 落到离线锁路径是安全的；
                //   ② 仍然在线、只是 Actor 收不下（邮箱满 / 正在关闭）→ 不能就地执行：
                //      该用户可能还有排在 Actor 里的写，就地执行会与它并发。
                if (onlineCheck.isOnline(userId)) {
                    throw new ItemWriteUnknownException("用户 " + userId + " 在线但 Actor 暂时收不下"
                            + "（邮箱满或正在关闭）：本次没有写入。按原 commandId 重试，不要换 id 重发");
                }
            }
            ReentrantLock lock = lockOf(userId);
            boolean locked;
            try {
                locked = lock.tryLock(waitMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ItemWriteUnknownException("等待用户 " + userId + " 的写锁时被中断："
                        + "这次写入可能没有执行，也可能已经执行 —— 按原 commandId 重查，不要换 id 重发", e);
            }
            if (!locked) {
                throw new ItemWriteUnknownException("用户 " + userId + " 的写锁在 " + waitMs
                        + "ms 内没拿到（另一个写者卡住了）：结果未知，按原 commandId 重查");
            }
            try {
                if (onlineCheck.isOnline(userId)) {
                    // 等锁期间用户上线了：Actor 才是他的串行上下文，回到上面那条路。
                    // 不能在持锁时投递并等待 —— 工作若也走这道闸门就会自己等自己。
                    continue;
                }
                return action.run();
            } finally {
                lock.unlock();
            }
        }
        throw new ItemWriteUnknownException("用户 " + userId + " 的在线状态在投递期间反复变化（" + MAX_ATTEMPTS
                + " 次）：结果未知，按原 commandId 重查");
    }

    private <T> Dispatch<T> dispatchAndWait(long userId, Action<T> action) {
        CompletableFuture<T> future = new CompletableFuture<>();
        ResultConst posted = dispatcher.post(userId, () -> {
            try {
                future.complete(action.run());
            } catch (Throwable t) {
                // 把动作里的异常（含 ItemCommandConflictException）原样交回调用线程，
                // 不要在这里折成「未知」：冲突是确定没执行。
                future.completeExceptionally(t);
            }
        });
        if (!posted.isSuccess()) {
            return new Dispatch<>(false, null);
        }
        try {
            return new Dispatch<>(true, future.get(waitMs, TimeUnit.MILLISECONDS));
        } catch (TimeoutException e) {
            throw new ItemWriteUnknownException("用户 " + userId + " 的 Actor 在 " + waitMs
                    + "ms 内没执行完：这次写入可能仍在进行 —— 按原 commandId 重查，不要换 id 重发", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ItemWriteUnknownException("等待用户 " + userId + " 的 Actor 时被中断："
                    + "结果未知，按原 commandId 重查", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("用户 " + userId + " 的物品写入抛了受检异常"
                    + "（动作不该声明 checked）", cause);
        }
    }

    private static ReentrantLock lockOf(long userId) {
        // 高低位混合：userId 通常是递增的，只用低位会让相邻 id 落进同一片。
        int hash = (int) (userId ^ (userId >>> 32));
        return LOCKS[Math.floorMod(hash, STRIPES)];
    }

    /**
     * 生产归属判定：{@code userId → 全局单元 → PlacementRuntime.decisionOf}。
     *
     * <p><b>为什么用 {@code unitIdOfUserAnywhere} 而不是本机口径</b>：GM 可能因为旧路由
     * 把命令发到了一台已经不再持有该单元的进程；本机口径查不到会返回空，从而被当成
     * 「无法判定」放行。全局口径能回答「这个单元归谁」，让写闸正确报 {@code NOT_OWNER}。
     *
     * <p><b>查不到就放行（{@code UNKNOWN}）</b>：没有归属快照 / 区服还没加载完 / 单元未登记
     * 时，行为必须与接入前一致；把它当成拒绝会让 P0 静态口径下的写入全部失败。
     */
    static PlacementDecision placementDecision(long userId) {
        PlacementRuntime runtime = PlacementRuntime.current().orElse(null);
        if (runtime == null) {
            return PlacementDecision.UNKNOWN;
        }
        OptionalInt unitId;
        try {
            unitId = ZoneService.instance.getTopologySnapshot().unitIdOfUserAnywhere(userId);
        } catch (RuntimeException e) {
            // 区服还没加载完：登录路径也依赖同一份快照，这里不能因此拒绝写入。
            return PlacementDecision.UNKNOWN;
        }
        if (unitId.isEmpty()) {
            return PlacementDecision.UNKNOWN;
        }
        return runtime.decisionOf(unitId.getAsInt());
    }

    private record Dispatch<T>(boolean dispatched, T value) {
    }
}
