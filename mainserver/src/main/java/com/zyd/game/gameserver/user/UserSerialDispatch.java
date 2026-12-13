package com.zyd.game.gameserver.user;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.Objects;

import com.zyd.game.engine.api.SessionRequestExecutor;
import com.zyd.game.gameserver.constant.ResultConst;

import com.zyd.game.gameserver.log.MainLogger;

/**
 * <b>「把工作交给这个用户」的唯一入口</b>：优先 UserActor（按 userId 分），投不出去再回落到会话 lane。
 *
 * <p><b>名字里的 serial 是承诺，不是修饰</b>：调用方拿到的保证只有一句 ——
 * 同一个 userId 的提交会<b>串行</b>执行（不同用户之间互不排队）。
 * 名字刻意不用 task：本工程的「任务」指游戏内的任务系统（{@code taskPointId} /
 * {@code onTaskPointChange}），两者混用会让人以为这里跑的是玩家任务。
 *
 * <p><b>为什么要这条回落链，而不是只用 Actor</b>：两种运行形态都还在用同一份业务代码 ——
 * <ul>
 *   <li>actor 可用：{@link UserActorRuntime}（首选）；</li>
 *   <li>actor 不可用（邮箱满 / runtime 已关闭 / 还没起）：会话 lane（同一会话 FIFO）。</li>
 * </ul>
 * 回落不是「容错」，而是「每一级都要能回答『为什么落到这里』」：
 * 落错级的后果是「同一用户被两个执行点并发修改」，所以只在上一级明确拒绝时才往下走。
 * 外部引擎的 userjob 回落已于 2026-11-16 随外部路径删除。
 *
 * <p><b>为什么不直跑</b>：直跑会把工作插到调用方正在处理的逻辑中间（例如注销收尾里再改同一个
 * {@code User}），破坏串行假设。宁可返回失败码让调用方按「没投出去」处置。
 *
 * <p><b>并发</b>：无状态；{@link #installForTest} 只给用例，用来钉住「按 userId 派发 + 回落顺序」。
 */
public final class UserSerialDispatch {

    private static final AtomicReference<UserSerialExecutor> ACTOR_FOR_TEST = new AtomicReference<>();

    private UserSerialDispatch() {
    }

    /**
     * 投递到该用户的串行上下文。
     *
     * @param userId 用户
     * @param job    要在这个用户的串行上下文里执行的工作
     * @return {@link ResultConst#SUCCESS} = 已投出（不保证已执行）；其它 = 没投出去
     */
    public static ResultConst post(long userId, Runnable job) {
        if (job == null) {
            return ResultConst.PARAM_ERROR;
        }
        UserSerialExecutor actor = actorExecutor();
        if (actor != null && actor.submit(userId, job)) {
            return ResultConst.SUCCESS;
        }
        // 回落：引擎的会话 lane（按 sessionIdKey）。它要求「用户此刻有会话」——
        // 没有会话（离线用户）时这一级不可用，只能返回失败码。
        SessionRequestExecutor lane = UserHandler.instance.laneExecutorOrNull();
        if (lane != null) {
            User online = UserService.instance.getOnlineUserByUserId(userId);
            if (online != null) {
                return UserLaneDispatch.post(lane, online.getSessionIdKey(), userId, job);
            }
        }
        MainLogger.userLog.warn("<UserSerialDispatch> 没有可用的投递通道，工作未投出：userId={} laneInstalled={}",
                userId, lane != null);
        return ResultConst.EXCEPTION;
    }

    /**
     * 投给该用户的串行上下文，<b>执行时</b>再确认玩家仍在线：已下线就什么都不做（不抛异常）。
     *
     * <p><b>为什么在执行时再确认</b>：投递与执行之间玩家可能已经注销。定时广播这类动作对此无事可做，
     * 把「正常下线」抛成异常，只会在执行线程的通用异常处理里留下一条看不出问题的堆栈。
     *
     * <p><b>不预检查</b>：是否在线只以执行时的结果为准；投递前多查一次，只会多一个随后会变的答案。
     *
     * @param userId            用户
     * @param onlineUserGetter  按 userId 取在线玩家，取不到返回 {@code null}（必须线程安全）
     * @param work              对仍在线的玩家执行的工作
     * @return {@link ResultConst#SUCCESS} = 已投出（不保证已执行，也不保证执行时玩家仍在线）；其它 = 没投出去
     */
    public static ResultConst postIfStillOnline(long userId, Function<Long, User> onlineUserGetter,
                                                Consumer<User> work) {
        Objects.requireNonNull(onlineUserGetter, "onlineUserGetter");
        Objects.requireNonNull(work, "work");
        return post(userId, () -> {
            User user = onlineUserGetter.apply(userId);
            if (user != null) {
                work.accept(user);
            }
        });
    }

    /**
     * 当前是否会把工作投给用户 Actor（{@code false} = 只能用会话 lane）。
     *
     * <p><b>调用方为什么需要知道</b>：从<b>会话 lane 内部</b>再往「该用户的串行上下文」投递时，
     * 回落那一级正好会投到同一个 lane 上 —— 而后投出的任务要等当前任务返回才可能执行，
     * 于是「投递 + 等待」会自我阻塞（直到超时）。知道 Actor 在不在，就能选
     * 「投给 Actor 并等」还是「就地执行」（就地执行与回落用的是同一个执行点，语义不变）。
     *
     * <p>实现是把 {@link #actorExecutor()} 的判定透出来，判据与 {@link #post} 完全一致 ——
     * 各自判断一次会让两边对「actor 在不在」得出不同结论。
     */
    public static boolean actorAvailable() {
        return actorExecutor() != null;
    }

    /** 当前该用的 actor 执行器；{@code null} = 不用 actor（用例注入或运行期不可用）。 */
    private static UserSerialExecutor actorExecutor() {
        UserSerialExecutor injected = ACTOR_FOR_TEST.get();
        if (injected != null) {
            return injected;
        }
        try {
            return UserActorRuntime.instance();
        } catch (RuntimeException e) {
            // 读不到 actor 配置（例如引擎还没起）：回落到会话 lane。
            // 这里不抛：投递路径在登录/注销主链上，配置缺失不该让登录失败。
            MainLogger.userLog.debug("<UserSerialDispatch> user actor 不可用，回落到会话 lane：{}", e.toString());
            return null;
        }
    }

    /** 只给用例：注入替身 actor 执行器（{@code null} = 恢复真实实现）。 */
    static void installForTest(UserSerialExecutor executor) {
        ACTOR_FOR_TEST.set(executor);
    }
}
