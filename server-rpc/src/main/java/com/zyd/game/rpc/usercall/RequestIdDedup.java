package com.zyd.game.rpc.usercall;

import java.util.LinkedHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>跨进程任务的幂等表</b>：按 {@code requestId} 记录「谁在跑、跑出了什么结论」。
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
 * <p><b>容量与淘汰</b>：FIFO 容量 {@value #DEFAULT_CAPACITY}，满了淘汰最旧的。
 * 代价写清楚：<b>被淘汰的 id 再出现会被当成「第一次」</b>。所以调用方的重试窗口不能长到
 * 「中间夹了 64 个新请求」—— 正常重试（秒级、几次）远小于这个窗口。
 * 执行中的占位也参与淘汰：它只是「正在跑」的短窗口，不承载业务状态。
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

    private final int capacity;

    private final ReentrantLock lock = new ReentrantLock();

    /** 按插入顺序淘汰；{@code null} 值 = 已占用、仍在执行（尚无结论）。 */
    private final LinkedHashMap<String, String> entries;

    public RequestIdDedup() {
        this(DEFAULT_CAPACITY);
    }

    public RequestIdDedup(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("容量必须为正：" + capacity);
        }
        this.capacity = capacity;
        this.entries = new LinkedHashMap<String, String>(capacity * 2, 0.75f, false);
    }

    /**
     * 尝试占用一个幂等键。
     *
     * @param requestId 幂等键（不能为空；空键无法去重，必须当调用方错误拒绝）
     * @return {@code true} = 这次请求负责执行；{@code false} = 已有记录（执行中或已完成），
     *         <b>不要执行</b>，先用 {@link #completedOutcome(String)} 取已有结论
     */
    public boolean tryBegin(String requestId) {
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("requestId 不能为空（没有幂等键就无法去重）");
        }
        lock.lock();
        try {
            if (entries.containsKey(requestId)) {
                return false;
            }
            evictIfFull();
            entries.put(requestId, null);
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 已有的结论。
     *
     * @return 第一次执行得到的原因码；{@code null} = 没有记录，或仍在执行中
     */
    public String completedOutcome(String requestId) {
        lock.lock();
        try {
            return entries.get(requestId);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 记录终态结论（只在 {@link #tryBegin(String)} 返回 {@code true} 之后调用）。
     *
     * <p>被容量淘汰后仍会写回：宁可让旧结论多留一格，也不让「执行完却记不上」变成未知状态。
     *
     * @param outcome 机器可读的原因码（例如 {@code OK} / {@code USER_OFFLINE} / {@code EXECUTION_FAILED}）
     */
    public void complete(String requestId, String outcome) {
        if (outcome == null || outcome.isBlank()) {
            throw new IllegalArgumentException("没有结论就不能标记完成（否则重试会拿到空原因）");
        }
        lock.lock();
        try {
            if (!entries.containsKey(requestId)) {
                evictIfFull();
            }
            entries.put(requestId, outcome);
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

    /** 容量。 */
    public int capacity() {
        return capacity;
    }

    private void evictIfFull() {
        if (entries.size() >= capacity) {
            entries.remove(entries.keySet().iterator().next());
        }
    }
}
