package com.zyd.game.engine.session;
import com.zyd.game.engine.api.session.SessionCloseReason;

import java.util.concurrent.TimeUnit;

/**
 * 会话空闲判定策略：把"这个会话本轮该做什么"从扫描循环里抽出来，做成可单测的纯判定。
 * <p>
 * <b>为什么单独一个类</b>：原实现把三类阈值（未验证超时 / 空闲开始 / 空闲踢出）和一段
 * "按周期补发空闲事件"的补偿逻辑内联在 {@code SessionManager#checkSessionState} 的循环体里，
 * 既读不出优先级顺序，也只能靠起一个真实服务器来验证。
 * 抽成纯函数后，"给定时间戳该不该踢"可以用断言直接测（不需要网络、不需要线程）。
 * <p>
 * <b>判定优先级（与抽出来之前逐字一致）</b>：
 * <ol>
 *   <li>未通过验证且超过验证超时 → 关会话（{@code VALIDATE_TIMEOUT}）；</li>
 *   <li>否则超过空闲踢出时长 → 关会话（{@code IDLE_KICK_OUT}）；</li>
 *   <li>否则超过空闲起始时长 → 投递空闲事件（按周期补发）；</li>
 *   <li>否则什么都不做。</li>
 * </ol>
 * 三条分支互斥：命中前一条就不会走后面 —— 所以"要关会话的会话不会再收到空闲事件"。
 * <p>
 * <b>状态写回</b>：{@link #evaluate} 会更新会话上的空闲事件锚点（{@code latestIdleTriggerTimeNS}）。
 * 这是刻意的 —— 补发逻辑需要记住"上次投递到哪"，而这个状态天然属于会话。
 * 因此本类<b>必须在会话的串行上下文里被调用</b>（当前是 {@link SessionScheduler#THREAD_NAME} 单线程），
 * 否则锚点的读改写会互相覆盖。
 * <p>
 * <b>无状态</b>：所有字段都是本轮扫描的阈值快照，可以在每轮扫描重建 ——
 * 这样配置文件改了阈值下一轮就生效，不需要重启。
 */
final class SessionIdlePolicy {

    /**
     * 单轮扫描里对同一个会话补发空闲事件的上限。
     * <p>
     * 为什么需要上限：{@code round} 由"距上次锚点的时长 / 事件周期"算出，如果进程被长时间
     * 挂起（长 GC、断点、时钟跳变），{@code round} 会很大，一次性投递会把事件总线刷爆。
     * 注意锚点仍按<b>整轮</b>推进（见 {@link #evaluate}），所以被丢弃的只是"历史欠账"，
     * 不会在后续周期里持续补发。
     */
    private static final int MAX_IDLE_EVENT_BURST = 100;

    private long validateTimeoutNS;
    private long idleStartTimeNS;
    private long idleEventPeriodNS;
    private long idleKickOutNS;

    private SessionIdlePolicy(long validateTimeoutNS, long idleStartTimeNS, long idleEventPeriodNS, long idleKickOutNS) {
        this.validateTimeoutNS = validateTimeoutNS;
        this.idleStartTimeNS = idleStartTimeNS;
        this.idleEventPeriodNS = idleEventPeriodNS;
        this.idleKickOutNS = idleKickOutNS;
    }

    /**
     * 用显式阈值构造（包内可见，供 {@link #fromConfig} 与用例使用）。
     * <p>
     * 用例需要能自由指定阈值才能覆盖"未验证超时 / 空闲起始 / 空闲踢出"三条分支的边界，
     * 而 {@link #fromConfig} 只能从服务器配置取值（起服务器才能测）。
     */
    static SessionIdlePolicy of(long validateTimeoutNS, long idleStartTimeNS, long idleEventPeriodNS, long idleKickOutNS) {
        return new SessionIdlePolicy(validateTimeoutNS, idleStartTimeNS, idleEventPeriodNS, idleKickOutNS);
    }

    /**
     * 从服务器配置取本轮阈值，但<b>未验证超时用调用方给的值</b>。
     * <p>
     * <b>为什么需要这个重载</b>（2026-10-15 加 UDP 认领）："未通过验证 → 关会话"这条分支对
     * UDP 端点有<b>另一个语义</b> —— UDP 会话由数据报的源地址建立、天生不是已验证的，
     * 所以这条分支实际是"<b>未认领会话的回收超时</b>"，而它的取值必须来自
     * {@code udp.claimTimeoutMS} 而不是 {@code session.validateTimeoutMS}
     * （后者在基准配置里是 1 小时，语义完全不同，见设计文档 D4）。
     * <p>
     * <b>为什么由调用方传值、而不是本类去认端点类型</b>：{@link SessionIdlePolicy} 在
     * {@code session} 包里，它不该知道"有哪些传输、每种传输怎么算未验证" ——
     * 那是各端点自己的事（{@code UdpSessionManager} 覆写
     * {@code SessionManager.validateTimeoutMS()} 来回答）。
     *
     * @param server            运行时门面（取空闲起始 / 空闲周期 / 空闲踢出三项）
     * @param validateTimeoutMS 未验证超时（毫秒）；UDP 端点传的是 {@code udp.claimTimeoutMS}
     */
    static SessionIdlePolicy fromConfig(SessionRuntimeView runtime, long validateTimeoutMS) {
        return new SessionIdlePolicy(
                TimeUnit.MILLISECONDS.toNanos(validateTimeoutMS),
                TimeUnit.SECONDS.toNanos(runtime.getConfig().getSessionIdleStartTimeS()),
                TimeUnit.MILLISECONDS.toNanos(runtime.getConfig().getSessionIdleEventPeriodMS()),
                TimeUnit.SECONDS.toNanos(runtime.getConfig().getSessionIdleKickoutTimeS()));
    }

    /** 用当前配置刷新阈值（P1-3：热更新语义保留，但不每轮新建策略对象）。 */
    void updateFromConfig(SessionRuntimeView runtime, long validateTimeoutMS) {
        this.validateTimeoutNS = TimeUnit.MILLISECONDS.toNanos(validateTimeoutMS);
        this.idleStartTimeNS = TimeUnit.SECONDS.toNanos(runtime.getConfig().getSessionIdleStartTimeS());
        this.idleEventPeriodNS = TimeUnit.MILLISECONDS.toNanos(runtime.getConfig().getSessionIdleEventPeriodMS());
        this.idleKickOutNS = TimeUnit.SECONDS.toNanos(runtime.getConfig().getSessionIdleKickoutTimeS());
    }

    /**
     * 判定单个会话本轮要做的事。
     *
     * @param session 待判定会话
     * @param nowNS   本轮扫描的统一时间基准（整轮用同一个值，避免同一轮里不同会话判据不一致）
     * @return 判定结果；不会返回 {@code null}
     */
    Decision evaluate(SessionIdleView session, long nowNS) {
        if (!session.isValidated() && session.getRegisterTimeNS() + validateTimeoutNS < nowNS) {
            return Decision.close(SessionCloseReason.VALIDATE_TIMEOUT);
        }
        if (session.getLatestRqstTimeNS() + idleKickOutNS < nowNS) {
            return Decision.close(SessionCloseReason.IDLE_KICK_OUT);
        }
        if (session.getLatestRqstTimeNS() + idleStartTimeNS >= nowNS) {
            return Decision.NONE;
        }
        long lastTriggerNS = session.getLatestIdleTriggerTimeNS();
        if (lastTriggerNS <= 0) {
            session.setLatestIdleTriggerTimeNS(nowNS);
            return Decision.idleEvent(1);
        }
        long round = (nowNS - lastTriggerNS) / idleEventPeriodNS;
        if (round <= 0) {
            return Decision.NONE;
        }
        // 锚点按整轮推进（而不是只推进实际补发的那几条）：挂起恢复后不保留历史欠账。
        // 用 long 运算而不是先 (int) 强转：round 很大时强转会溢出成负数，
        // 结果既补发不出事件、锚点还会被往回拨。
        session.setLatestIdleTriggerTimeNS(lastTriggerNS + idleEventPeriodNS * round);
        return Decision.idleEvent((int) Math.min(round, MAX_IDLE_EVENT_BURST));
    }

    /**
     * 判定结果：要么"关会话 + 原因"，要么"投递 N 条空闲事件"，要么"什么都不做"。
     * <p>
     * 用一个不可变结果对象而不是让策略直接去调 {@code closeSessionHandler} / 事件总线：
     * 策略保持纯函数，副作用（关会话、投事件）留给调用方，这样判定本身可测。
     */
    record Decision(String closeReason, int idleEventCount) {

        /** 什么都不做。 */
        static final Decision NONE = new Decision(null, 0);

        static Decision close(String reason) {
            return new Decision(reason, 0);
        }

        static Decision idleEvent(int count) {
            return new Decision(null, count);
        }

        boolean needClose() {
            return closeReason != null;
        }
    }
}
