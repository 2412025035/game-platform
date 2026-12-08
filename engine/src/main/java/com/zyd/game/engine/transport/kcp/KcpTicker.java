package com.zyd.game.engine.transport.kcp;

import java.util.concurrent.TimeUnit;

import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.session.SessionCloseReason;

import io.netty.channel.EventLoop;

/**
 * KCP 的<b>按需推进器</b>（backlog 第 12 条落地，2026-12-07）。
 *
 * <h2>它替换了什么</h2>
 * 过去 {@code KcpNettyEngine} 每 {@code kcp.interval}（默认 10ms）在一条 EventLoop 上
 * <b>遍历全部会话</b>调用 {@code session.tick(now)}。空闲连接没有任何待办，却照样每 10ms
 * 被扫一次 —— 1 万条空闲连接就是每秒 100 万次无效推进。
 * <p>
 * 现在改成"按会话、按需挂任务"：
 * <ul>
 *   <li><b>什么都待办</b>（没有待发数据、没有待确认数据、没有待回 ACK、没有窗口探测）→
 *       <b>不挂定时器</b>（{@link #NO_TIMER}）；</li>
 *   <li>有 todo → 在下一个 {@code interval} 醒一次，推进后重新判断；</li>
 *   <li>入站收到数据后（产生了待回 ACK）调用 {@link #ensureScheduled(KcpSessionImpl)}，
 *       最迟 {@code interval} 内把 ACK 发出去 —— <b>与原来的 10ms 扫描延迟一致</b>，
 *       所以不会破坏"ACK 搭响应便车"的既有优化（见 §二十二·九）。</li>
 * </ul>
 *
 * <h2>为什么不是"按 {@code Kcp.check()} 精确到期"</h2>
 * {@code Kcp.check()} 在 {@code updated == 0} 时返回 {@code current}，直接拿来当到期时间会忙等；
 * 而且它把结果夹到不超过 {@code interval}。既然它不会让我们睡得更久，
 * 用"有 todo 就 {@code now + interval}、没 todo 就不挂"更简单，也不会改变推进节奏。
 *
 * <h2>时间回绕</h2>
 * {@link KcpClock#nowMs()} 是 32 位毫秒（约 49 天回绕）。所有比较都走 {@link #delta}，
 * <b>不要</b>直接比大小 —— 回绕点会"刚到期"判成"很久以前"。
 *
 * <h2>线程</h2>
 * 所有方法都只在<b>该端点 Channel 的 EventLoop</b> 上调用（入站、出站任务、定时任务都在那里），
 * 所以 {@code tickScheduled}/{@code nextTickMs} 不需要同步。
 */
final class KcpTicker {

    /** {@link #computeNextDueMs} 的哨兵：不需要定时器。 */
    static final int NO_TIMER = Integer.MIN_VALUE;

    private final EventLoop eventLoop;
    private final KcpSessionManager sessionManager;
    private final int intervalMs;

    KcpTicker(EventLoop eventLoop, KcpSessionManager sessionManager, int intervalMs) {
        this.eventLoop = eventLoop;
        this.sessionManager = sessionManager;
        this.intervalMs = Math.max(1, intervalMs);
    }

    /**
     * 计算下一次推进时间（<b>纯函数</b>，便于直接单测）。
     *
     * @param nowMs         当前时间（32 位毫秒）
     * @param intervalMs    刷新间隔（{@code <= 0} 时按 1ms 处理）
     * @param pendingOutput 是否还有需要 flush 的内容
     * @return 到期时间；没有待办时返回 {@link #NO_TIMER}
     */
    static int computeNextDueMs(int nowMs, int intervalMs, boolean pendingOutput) {
        if (!pendingOutput) {
            return NO_TIMER;
        }
        return nowMs + Math.max(1, intervalMs);
    }

    /**
     * 回绕安全的差值（与 {@code Kcp.diff} 同语义）：正数 = {@code laterMs} 在 {@code earlierMs} 之后。
     */
    static int delta(int laterMs, int earlierMs) {
        return laterMs - earlierMs;
    }

    /**
     * 确保这条会话"在该醒的时候会醒"（幂等）。
     * <p>
     * 没有待办时什么都不做（这正是省 CPU 的地方）；已有任务时不重复挂。
     */
    void ensureScheduled(KcpSessionImpl session) {
        if (session.isClosed() || session.isWillClose() || session.tickScheduled()) {
            return;
        }
        int now = KcpClock.nowMs();
        int due = computeNextDueMs(now, intervalMs, session.hasPendingOutput());
        if (due == NO_TIMER) {
            return;
        }
        session.markTickScheduled(due);
        long delay = Math.max(1L, (long) delta(due, now));
        eventLoop.schedule(() -> onTick(session), delay, TimeUnit.MILLISECONDS);
    }

    /** 单次推进：到点则 {@code tick}，然后按"还有没有待办"决定是否再挂。 */
    private void onTick(KcpSessionImpl session) {
        session.clearTickScheduled();
        if (session.isClosed() || session.isWillClose()) {
            return;
        }
        int now = KcpClock.nowMs();
        if (delta(session.nextTickMs(), now) > 0) {
            // 理论上不会发生（Netty 不会提前触发）；真发生了就按新时间重挂，不要空转。
            ensureScheduled(session);
            return;
        }
        try {
            session.tick(now);
        } catch (Throwable t) {
            EngineLogger.defaultLog.error("<KcpTicker> 推进 KCP 连接失败：{}", session, t);
        }
        if (session.isDead()) {
            // 对端彻底静默时不会再进 channelRead0，死链只能在这里发现（P1-2 的修复）。
            EngineLogger.defaultLog.warn("<KcpTicker> KCP 连接已死链（重传次数达到上限），关闭该会话；"
                    + "客户端需要重新建连：{}", session);
            sessionManager.closeSessionAsync(session, SessionCloseReason.KCP_DEAD_LINK, 0);
            return;
        }
        ensureScheduled(session);
    }
}
