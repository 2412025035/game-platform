package com.zyd.game.gameserver.user.login;

import com.zyd.game.engine.api.SessionRequestExecutor;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.user.UserConstTextIdHelper;
import com.zyd.game.gameserver.user.UserResultConst;

/**
 * 在<b>引擎 lane</b> 上驱动一次「登录注册」——替代 userjob 在登录链里的两个职责：
 * <b>同一用户的串行化</b>与<b>注册编排</b>（校验 → 注册 → 失败回包）。
 *
 * <h2>为什么必须有这一步</h2>
 * 登录的业务主体（取/建 User、顶号、置已验证、发成功回包、派发事件）写在
 * {@link AbstractLoginRegistrar} 里，但历史上<b>驱动它的是 userjob</b>：
 * {@code UserHandler.handleLogin} 把「会话句柄 + 注册主体」交给
 * {@code IUserJobClient.registerUserJobSession(...)}，由 userjob 决定「在哪台机器、哪个 job session、
 * 什么顺序」执行校验与注册。自有引擎没有 userjob，于是必须有人补上「驱动」这一层 ——
 * 否则登录永远不会发生（现象是「连上了、没有回包」，日志里也没有错误）。
 *
 * <h2>只依赖自有契约（2026-11-02）</h2>
 * 本类只认 {@link LoginRegisterPlan} 的三个方法，<b>不 import 任何 userjob 类型</b>。
 * 这样「自有引擎的登录链是否还依赖 userjob」这个问题有了明确答案：不依赖。
 * userjob 那条路径已于 2026-11-16 删除，{@link AbstractLoginRegistrar} 现在只由本类驱动。
 *
 * <h2>编排顺序（与 userjob 一致的部分 / 刻意不同的部分）</h2>
 * <ol>
 *   <li>{@code validate(sessionHandle)} —— 校验（含建号/预处理），失败则 {@code onRejected(...)} 并结束；</li>
 *   <li>成功则 {@code register(sessionHandle, preMachineLocationInfo)}；</li>
 *   <li><b>刻意不做</b> userjob 的 {@code notifyOldJobSessionWillBeKickOut}：那是「旧会话在<b>另一台机器</b>」
 *       时通知对端踢人；单进程本地路径的顶号由 {@code UserManager.instance.login(user)} 返回
 *       {@code false} → {@code LOGIN_BE_PREEMPTED} 处理（见 {@code doRegisterLocal}）。
 *       跨机顶号属远程命令片（RPC04），不在本类范围。</li>
 * </ol>
 *
 * <h2>为什么 preMachineLocationInfo 传空串</h2>
 * 它只用于 {@code UserManager.takeOfflineUser(userId, machine)} 的「同机复用/换机销毁」判定
 * （见 {@code mainserver/docs/lifecycle-and-concurrency.md}）。本地驱动没有 userjob 的机器标识，
 * 传空串的后果是<b>更保守</b>（倾向于销毁而不是复用离线对象），不会把别的机器的对象当成本机的。
 * 接回机器位置能力时再传真实值。
 *
 * <h2>并发</h2>
 * 任务通过 {@code submit} 投递到 {@code sessionIdKey} 的车道：同一会话严格 FIFO、
 * 不同会话并行（2026-10-30 实测：20 个任务 `MAX_IN_FLIGHT 1`、顺序保持、跑在虚拟线程上）。
 * 本类自身无状态。
 *
 * <p><b>为什么是 public</b>：{@code dev} 包的探针要用 {@link #startedCount()} 判断
 * 「这次登录到底走的是 lane 还是 userjob」。理由与 {@code InfrastructureBootstrap} 的进程内计数相同 ——
 * 迁移期需要一个能被外部读到的精确信号，而不是靠日志推断。
 */
public final class LocalRegisterDriver {

    /**
     * 「本驱动真的跑过几次」——<b>迁移期可观测出口</b>。
     *
     * <p><b>为什么要有这个计数</b>：登录成功只说明「回包 resultConst=1」，不能说明
     * 「注册真的在 lane 上跑过」。计数在<b>任务真正开始执行</b>时 +1，不是提交时 +1 ——
     * 提交成功但 lane 没起来时它保持 0，这正是「装了但没生效」那种情况。
     * （外部引擎的 userjob 路径已于 2026-11-16 删除，现在不存在「第二条路」，
     * 但这个信号仍然有用：它区分「投递成功」与「真的执行了」。）
     *
     * <p><b>并发</b>：{@link java.util.concurrent.atomic.AtomicInteger}；多会话并行提交，
     * 读的一方（探针/监控）不承担同步语义。
     */
    private static final java.util.concurrent.atomic.AtomicInteger STARTED =
            new java.util.concurrent.atomic.AtomicInteger();

    private LocalRegisterDriver() {
    }

    /** 本驱动已开始执行的注册次数（迁移期判据，见 {@link #STARTED} 的说明）。 */
    public static int startedCount() {
        return STARTED.get();
    }

    /**
     * 把一次登录注册投递到会话 lane 上执行。
     *
     * @param lane         引擎的会话串行执行器（{@code ServerContext#sessionRequestExecutor()}）
     * @param sessionIdKey 目标会话的 id（lane 的分片键，也是「同一会话串行」的判据）
     * @param sessionHandle 会话句柄（提供引擎会话，注册成功后业务属性会绑到它上面）
     * @param plan         注册编排（校验/注册/失败回包都由它提供）
     */
    public static void registerOnLane(SessionRequestExecutor lane, int sessionIdKey,
                                      LoginSessionHandle sessionHandle, LoginRegisterPlan plan) {
        lane.submit(sessionIdKey, () -> {
            STARTED.incrementAndGet();
            registerLocally(sessionHandle, plan);
        });
    }

    /**
     * 同步执行一次注册编排（已在本会话的串行上下文里时直接调它，避免多绕一次队列）。
     *
     * <p>失败路径<b>必须</b>走 {@code onRejected}：它负责回包 + 关会话
     * （{@code notifyLoginFailAndCloseSession}）。直接 return 的话客户端会一直等到超时，
     * 而服务端没有任何错误日志 —— 这是登录链最容易漏的一条。
     */
    static void registerLocally(LoginSessionHandle sessionHandle, LoginRegisterPlan plan) {
        LoginRegisterPlan.Validation validation;
        try {
            validation = plan.validate(sessionHandle);
        } catch (Throwable t) {
            MainLogger.userLog.error("<LocalRegisterDriver> validate error, sessionHandle={}", sessionHandle, t);
            plan.onRejected(sessionHandle, UserResultConst.ZONE_IS_CLOSING, UserConstTextIdHelper.LOGIN_PROMPT_EXCEPTION);
            return;
        }
        // 返回 null 的实现违反契约（见 LoginRegisterPlan#validate 的说明）：这里按「通过」处理，
        // 与外部路径「没返回失败结果就是通过」的语义一致，不额外制造一条只在 lane 上生效的失败规则。
        if (validation != null && !validation.success) {
            plan.onRejected(sessionHandle, validation.resultConst, validation.failTextUId);
            return;
        }
        plan.register(sessionHandle, "");
    }
}
