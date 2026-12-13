package com.zyd.game.rpc.usercall;

import java.util.LinkedHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>跨进程任务的幂等表</b>：按 {@code requestId} 记录「谁在跑、跑出了什么结论」，并绑定请求内容。
 *
 * <h2>为什么不能只记「见过」</h2>
 * 只记见过会让两个方向都出错：
 * <ul>
 *   <li>第一次的结论是 {@code USER_OFFLINE}（没有执行任何动作），重试却回 {@code DUPLICATE}，
 *       调用方把「见过」当成「做过了」，于是 GM 报踢人成功而用户还在线；</li>
 *   <li>反过来把 {@code DUPLICATE} 一律当失败，会让「执行成功、应答丢失」的重试被误报成失败。</li>
 * </ul>
 * 所以这里区分三种状态：<b>执行中</b>（占位、无结论）、<b>已完成</b>（有可重放的原因码）、
 * <b>不存在</b>。重试拿到的是第一次的结论，而不是一个笼统的「重复」。
 *
 * <h2>为什么要绑定请求内容</h2>
 * 去重表只按 {@code requestId} 判重。如果调用方给两个<b>不同</b>的请求配了同一个 id
 * （例如一批操作共用一个 id，只改了目标用户），第二次请求会被当成第一次的重试：
 * 不执行，并把<b>第一次的结论</b>回给它 —— 「用户 A 不在线」被回给了用户 B 的请求，
 * 或者「用户 A 已踢」被报成 B 已踢。所以每条记录同时存一份<b>请求内容的指纹</b>
 * （见 {@link #begin(String, String)}）：同一 id、同一内容才算重试；同一 id、不同内容是
 * {@link Verdict#CONFLICT}，既不执行也不重放。
 *
 * <p><b>容量与淘汰</b>：FIFO 容量 {@value #DEFAULT_CAPACITY}，满了淘汰最旧的。
 * 代价写清楚：<b>被淘汰的 id 再出现会被当成「第一次」</b>。所以调用方的重试窗口不能长到
 * 「中间夹了 64 个新请求」—— 正常重试（秒级、几次）远小于这个窗口。
 * 执行中的占位也参与淘汰：它只是「正在跑」的短窗口，不承载业务状态。
 * 每次淘汰都会计入 {@link #evictions()}，供处理器上报（淘汰说明重试窗口正在被挤占）。
 *
 * <p><b>不落盘</b>：重启后表清空（与「持久化待定」一致）。将来要「重启不丢」时，
 * 这个类的判定必须与持久化表保持一致（见设计草案 §3.4 的三处改动）。
 *
 * <p><b>并发</b>：一把 {@link ReentrantLock}（模块约定禁用 {@code synchronized}）。
 * 临界区只有「查表 + 插入 + 可能淘汰一个」，没有 IO，也不会回调业务。
 */
public final class RequestIdDedup {

    /** 默认容量：与广播的 {@code PeerReloadOperation} 一致。 */
    public static final int DEFAULT_CAPACITY = 64;

    /** {@link #begin(String, String)} 对「这次请求该怎么处理」的答复。 */
    public enum Verdict {

        /** 表里没有这个 id（或已被淘汰）：这次请求负责执行。 */
        EXECUTE,

        /** 同一 id、同一内容的请求已有结论：不要执行，重放 {@link Attempt#outcome()}。 */
        REPLAY,

        /** 同一 id、同一内容的请求仍在执行：不要执行，也没有结论可重放。 */
        IN_PROGRESS,

        /** 同一 id 配了不同的内容：不要执行，也不要重放（多半是调用方的幂等键生成有误）。 */
        CONFLICT
    }

    /**
     * 一次 {@link #begin(String, String)} 的答复。
     *
     * @param verdict 该怎么处理
     * @param outcome 已有的结论；只在 {@link Verdict#REPLAY} 时非空
     */
    public record Attempt(Verdict verdict, String outcome) {

        private static final Attempt EXECUTE = new Attempt(Verdict.EXECUTE, null);

        private static final Attempt IN_PROGRESS = new Attempt(Verdict.IN_PROGRESS, null);

        private static final Attempt CONFLICT = new Attempt(Verdict.CONFLICT, null);

        private static Attempt replay(String outcome) {
            return new Attempt(Verdict.REPLAY, outcome);
        }
    }

    private static final class Entry {

        private final String fingerprint;

        /** {@code null} = 已占用、仍在执行（尚无结论）。 */
        private String outcome;

        private Entry(String fingerprint, String outcome) {
            this.fingerprint = fingerprint;
            this.outcome = outcome;
        }
    }

    private final int capacity;

    private final ReentrantLock lock = new ReentrantLock();

    /** 按插入顺序淘汰。 */
    private final LinkedHashMap<String, Entry> entries;

    /** 累计淘汰条数（只在锁内修改）。 */
    private long evictions;

    public RequestIdDedup() {
        this(DEFAULT_CAPACITY);
    }

    public RequestIdDedup(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("容量必须为正：" + capacity);
        }
        this.capacity = capacity;
        this.entries = new LinkedHashMap<String, Entry>(capacity * 2, 0.75f, false);
    }

    /**
     * 判定这次请求该怎么处理（查表与占位在同一次加锁内完成）。
     *
     * @param requestId   幂等键（不能为空；空键无法去重，必须当调用方错误拒绝）
     * @param fingerprint 请求内容的指纹（不能为空；由契约的实现按请求字段生成，同一内容必须得到同一指纹）
     * @return 该怎么处理；{@link Verdict#EXECUTE} 时调用方执行后必须调
     *         {@link #complete(String, String, String)} 记下结论
     */
    public Attempt begin(String requestId, String fingerprint) {
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("requestId 不能为空（没有幂等键就无法去重）");
        }
        if (fingerprint == null || fingerprint.isBlank()) {
            throw new IllegalArgumentException("请求内容的指纹不能为空（没有它就无法区分重试与同键不同内容）");
        }
        lock.lock();
        try {
            Entry existing = entries.get(requestId);
            if (existing != null) {
                if (!existing.fingerprint.equals(fingerprint)) {
                    return Attempt.CONFLICT;
                }
                return existing.outcome == null ? Attempt.IN_PROGRESS : Attempt.replay(existing.outcome);
            }
            evictIfFull();
            entries.put(requestId, new Entry(fingerprint, null));
            return Attempt.EXECUTE;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 记录终态结论（只在 {@link #begin(String, String)} 返回 {@link Verdict#EXECUTE} 之后调用）。
     *
     * <p>被容量淘汰后仍会写回：宁可让旧结论多留一格，也不让「执行完却记不上」变成未知状态。
     *
     * @param requestId   幂等键
     * @param fingerprint 请求内容的指纹，必须与 {@link #begin(String, String)} 传入的相同
     * @param outcome     机器可读的原因码（例如 {@code OK} / {@code USER_OFFLINE} / {@code EXECUTION_FAILED}）
     */
    public void complete(String requestId, String fingerprint, String outcome) {
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("requestId 不能为空（没有幂等键就无法去重）");
        }
        if (fingerprint == null || fingerprint.isBlank()) {
            throw new IllegalArgumentException("请求内容的指纹不能为空（没有它就无法区分重试与同键不同内容）");
        }
        if (outcome == null || outcome.isBlank()) {
            throw new IllegalArgumentException("没有结论就不能标记完成（否则重试会拿到空原因）");
        }
        lock.lock();
        try {
            Entry existing = entries.get(requestId);
            if (existing != null) {
                if (!existing.fingerprint.equals(fingerprint)) {
                    throw new IllegalStateException("结论要记的请求与占位的请求内容不同：requestId=" + requestId);
                }
                existing.outcome = outcome;
                return;
            }
            evictIfFull();
            entries.put(requestId, new Entry(fingerprint, outcome));
        } finally {
            lock.unlock();
        }
    }

    /** 当前记录的条数（含执行中的占位；用于状态上报与用例断言）。 */
    public int size() {
        lock.lock();
        try {
            return entries.size();
        } finally {
            lock.unlock();
        }
    }

    /** 累计被容量淘汰的条数（用于状态上报：它增长说明重试窗口正在被新请求挤占）。 */
    public long evictions() {
        lock.lock();
        try {
            return evictions;
        } finally {
            lock.unlock();
        }
    }

    /** 容量。 */
    public int capacity() {
        return capacity;
    }

    private void evictIfFull() {
        if (entries.size() >= capacity) {
            entries.remove(entries.keySet().iterator().next());
            evictions++;
        }
    }
}
