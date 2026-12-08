package com.zyd.game.engine.session;

import java.util.concurrent.atomic.AtomicInteger;

import com.zyd.game.engine.api.session.MsgSeqGenerator;
import com.zyd.game.engine.api.session.Session;

/**
 * 单调递增的请求序号生成器（P2-4，2026-12-07）：每个会话独立计数，返回 {@code start, start+1, ...}。
 *
 * <h2>它解决什么</h2>
 * {@link MsgSeqGenerator} 这个扩展点过去只有 {@link DefaultMsgSeqGenerator}（恒返回 0），
 * 于是 {@code CmdPbWithSeqMessageHandler} 的校验实际退化成「客户端必须发 0」——
 * 既发现不了乱序、也发现不了重放（常数序列重放任意次都能通过）。
 * 本类提供一个开箱可用的实现，让这条防护<b>可以真的打开</b>。
 *
 * <h2>怎么用（必须两端约定一致）</h2>
 * <ol>
 *   <li>业务在登录成功后对这条会话调 {@code session.setRqstSeqGenerator(MonotonicMsgSeqGenerator.startingAtZero())}；</li>
 *   <li>客户端也按同样规则递增（0, 1, 2, ...）—— 服务端比对的是
 *       {@code session.nextRqstSeq()} 与请求里的 seq，两端不同步时请求会被拒并关会话。</li>
 * </ol>
 * <b>已知边界</b>：它只保证「值必须按序递增」。要防<b>重放</b>，客户端与服务端还必须约定
 * 一个会话级的随机起点（甚至混入随机种子），否则攻击者照抄递增序列仍能重放。
 *
 * <h2>并发约定</h2>
 * 计数器用 {@link AtomicInteger}，即使调用方不在会话串行上下文里也不会丢更新；
 * 但按契约它仍应只在会话的串行上下文里被调用（同一会话不会并发）。
 */
public final class MonotonicMsgSeqGenerator extends MsgSeqGenerator {

    /**
     * 会话属性键：用私有类型做 key，避免与业务自己的 {@code AtomicInteger.class} 属性互相覆盖。
     */
    private static final class Counter {
        private final AtomicInteger next = new AtomicInteger();
    }

    private final int start;

    /**
     * @param start 第一条请求期望的序号（含）
     */
    public MonotonicMsgSeqGenerator(int start) {
        this.start = start;
    }

    /** 从 0 开始（最常见的约定：客户端第一条带序号的请求发 0）。 */
    public static MonotonicMsgSeqGenerator startingAtZero() {
        return new MonotonicMsgSeqGenerator(0);
    }

    @Override
    public int nextMsgSeq(Session session) {
        Counter counter = session.getPropValue(Counter.class);
        if (counter == null) {
            Counter created = new Counter();
            created.next.set(start);
            session.setPropValue(Counter.class, created);
            counter = created;
        }
        return counter.next.getAndIncrement();
    }
}
