package com.zyd.game.misc.warzone.sync;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;

import com.zyd.game.misc.warzone.WarZoneNotPublishedException;
import com.zyd.game.misc.warzone.WarZoneSnapshot;

/**
 * 节点本地的战区快照缓存：<b>只回答「我手上这份能不能用」</b>，不负责去取。
 *
 * <p><b>四条不变量</b>（都由本类保证，用例逐条钉住）：
 * <ol>
 *   <li><b>版本单调</b>：{@code latest()} 永远是已加载的最大版本号。后到的旧版本照样存下来
 *       （跨服 / 延迟启动的活动要按固定版本启动），但<b>不会</b>把最新版本挤掉 ——
 *       乱序到达在多路刷新下是常态，不设这条会让缓存「回到上一期」且没有任何报错；</li>
 *   <li><b>摘要自洽</b>：{@code digestMatches()} 为 false 的快照<b>一律不存</b>并记成
 *       {@link Readiness.Status#NOT_READY_DIGEST_MISMATCH}。存下来就会在生效那一刻被业务读到
 *       「成员与摘要对不上」的数据，而任务书 §8.5 要求的是拦住活动、不是默默用；</li>
 *   <li><b>同版本不覆盖</b>：同一 {@code snapshotVersion} 的第二份内容<b>不替换</b>第一份
 *       （先到先得），并记一条问题（{@code problems}）。同一版本号两种内容说明存储或传输出了问题，
 *       猜哪份对都是错的 —— 保留先到的那份至少可复现；</li>
 *   <li><b>窗口衔接</b>：{@code effectiveToMs == -1} 是「直到下一个版本」，所以下一期到达时，
 *       本地那份旧快照的终点必须落到新版本的起点。不做这一步，缓存里的旧版本会变成「永远有效」，
 *       表现为「已经预加载了下一期，但生效时刻仍然用上一期」，而 readiness 还报 READY。</li>
 * </ol>
 *
 * <p><b>为什么不自动裁剪历史</b>：本类不读时钟，「该留多久」是部署策略（发布频率、恢复窗口），
 * 写死一个数字会把「按固定版本恢复一个月前的活动」悄悄弄坏。需要时显式调 {@link #pruneBelow}。
 *
 * <p><b>并发</b>：业务线程读、刷新线程写。用 {@link ReentrantLock} 而不是 {@code synchronized}
 * （本仓库禁用 {@code synchronized}）；读路径也加锁，因为返回的是不可变快照、
 * 但查找要遍历 {@link TreeMap}，无锁读会和写入并发修改冲突。
 */
public final class WarZoneNodeCache {

    /** 每个用途保留多少条问题记录：只用于排查，不是数据。 */
    private static final int MAX_PROBLEMS_PER_PURPOSE = 8;

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, PurposeState> states = new HashMap<>();

    /**
     * 收下一份已发布快照。
     *
     * @return true = 确实存进去了（新版本）；false = 没存（已存在同一份 / 摘要不符 / 同版本不同内容）
     */
    public boolean apply(WarZoneSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        String purpose = snapshot.purpose();

        // 摘要自洽性先判：这一份要不要用，与「本地有没有别的版本」无关。
        if (!snapshot.digestMatches()) {
            lock.lock();
            try {
                PurposeState state = state(purpose);
                state.rejected.put(snapshot.snapshotVersion(), new Rejected(snapshot,
                        Readiness.Status.NOT_READY_DIGEST_MISMATCH,
                        "版本 v" + snapshot.snapshotVersion() + " 的摘要与内容不符（声明 "
                                + snapshot.digest() + "）：已拒绝使用，不退回旧版本"));
                state.recordProblem("拒绝摘要不符的版本 v" + snapshot.snapshotVersion());
                return false;
            } finally {
                lock.unlock();
            }
        }

        lock.lock();
        try {
            PurposeState state = state(purpose);
            WarZoneSnapshot existing = state.versions.get(snapshot.snapshotVersion());
            if (existing != null) {
                if (!existing.digest().equals(snapshot.digest())) {
                    state.recordProblem("版本 v" + snapshot.snapshotVersion() + " 收到两份不同内容（已有摘要 "
                            + existing.digest() + "，新到 " + snapshot.digest() + "）：保留已有那份");
                }
                return false;
            }
            state.versions.put(snapshot.snapshotVersion(), snapshot);
            // 之前被拒的同一版本现在有了可用副本，旧拒绝记录必须清掉，否则会一直报 NOT_READY。
            state.rejected.remove(snapshot.snapshotVersion());
            state.reconcileOpenEnds();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** 本地已加载的最大版本；一份都没有返回空。 */
    public Optional<WarZoneSnapshot> latest(String purpose) {
        lock.lock();
        try {
            PurposeState state = states.get(purpose);
            if (state == null || state.versions.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(state.versions.lastEntry().getValue());
        } finally {
            lock.unlock();
        }
    }

    /** 指定版本；没加载过返回空（不会退化成「用最新」）。 */
    public Optional<WarZoneSnapshot> version(String purpose, long snapshotVersion) {
        lock.lock();
        try {
            PurposeState state = states.get(purpose);
            return state == null ? Optional.empty() : Optional.ofNullable(state.versions.get(snapshotVersion));
        } finally {
            lock.unlock();
        }
    }

    /**
     * {@code atMs} 时刻生效的快照（只查本地，不做任何 I/O）。
     *
     * @throws WarZoneNotPublishedException 本地没有覆盖该时刻的版本 —— 需要原因的调用方用
     *                                      {@link #readiness}，它会把「为什么没有」写清楚
     */
    public WarZoneSnapshot snapshotFor(String purpose, long atMs) {
        lock.lock();
        try {
            PurposeState state = states.get(purpose);
            WarZoneSnapshot covering = state == null ? null : state.covering(atMs);
            if (covering == null) {
                throw new WarZoneNotPublishedException(purpose, atMs);
            }
            return covering;
        } finally {
            lock.unlock();
        }
    }

    /** 就绪判定：能回答 / 不能回答 + 为什么。 */
    public Readiness readiness(String purpose, long atMs) {
        lock.lock();
        try {
            PurposeState state = states.get(purpose);
            if (state == null || state.versions.isEmpty()) {
                Rejected rejected = state == null ? null : state.rejectedCovering(atMs);
                if (rejected != null) {
                    return new Readiness(purpose, atMs, rejected.status(), 0L, 0L, rejected.reason());
                }
                return new Readiness(purpose, atMs, Readiness.Status.NOT_READY_NO_DATA, 0L, 0L,
                        "尚未加载任何已发布版本（先调用 WarZoneSync.pull，或确认该用途是否发布过）");
            }
            long latestVersion = state.versions.lastKey();
            WarZoneSnapshot covering = state.covering(atMs);
            if (covering != null) {
                return new Readiness(purpose, atMs, Readiness.Status.READY, covering.snapshotVersion(),
                        latestVersion, "");
            }
            Rejected rejected = state.rejectedCovering(atMs);
            if (rejected != null) {
                return new Readiness(purpose, atMs, rejected.status(), 0L, latestVersion, rejected.reason());
            }
            return new Readiness(purpose, atMs, Readiness.Status.NOT_READY_MISSING_VERSION, 0L, latestVersion,
                    state.describeGap(atMs));
        } finally {
            lock.unlock();
        }
    }

    /** 已加载的版本（按版本升序、不可变）。诊断与用例用；不要拿它做业务判断。 */
    public List<WarZoneSnapshot> loaded(String purpose) {
        lock.lock();
        try {
            PurposeState state = states.get(purpose);
            return state == null ? List.of() : List.copyOf(state.versions.values());
        } finally {
            lock.unlock();
        }
    }

    /** 最近被拒绝 / 冲突的记录（最多 8 条，新的在后）。供监控与排查使用。 */
    public List<String> problems(String purpose) {
        lock.lock();
        try {
            PurposeState state = states.get(purpose);
            return state == null ? List.of() : List.copyOf(state.problems);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 丢掉版本号小于 {@code minVersion} 的已加载版本与被拒记录。
     *
     * <p><b>危险动作</b>：被丢掉的版本再也答不出 {@link #snapshotFor}，仍在按固定版本运行的活动
     * 会变成 NOT_READY。只应由明确知道恢复窗口的部署策略调用。
     *
     * @return 实际丢掉的版本数
     */
    public int pruneBelow(String purpose, long minVersion) {
        lock.lock();
        try {
            PurposeState state = states.get(purpose);
            if (state == null) {
                return 0;
            }
            int removed = 0;
            List<Long> toRemove = new ArrayList<>();
            for (Long version : state.versions.keySet()) {
                if (version < minVersion) {
                    toRemove.add(version);
                }
            }
            for (Long version : toRemove) {
                state.versions.remove(version);
                removed++;
            }
            state.rejected.keySet().removeIf(version -> version < minVersion);
            return removed;
        } finally {
            lock.unlock();
        }
    }

    /** 清空一个用途（重连后要求「从零重拉」时用）。 */
    public void clear(String purpose) {
        lock.lock();
        try {
            states.remove(purpose);
        } finally {
            lock.unlock();
        }
    }

    private PurposeState state(String purpose) {
        return states.computeIfAbsent(purpose, key -> new PurposeState());
    }

    /** 被拒绝的一份快照：留着是为了回答「为什么不可用」，不是为了用它。 */
    private record Rejected(WarZoneSnapshot snapshot, Readiness.Status status, String reason) {

        boolean covers(long atMs) {
            return snapshot.effectiveAt(atMs);
        }
    }

    private static final class PurposeState {

        private final TreeMap<Long, WarZoneSnapshot> versions = new TreeMap<>();
        private final TreeMap<Long, Rejected> rejected = new TreeMap<>();
        private final Deque<String> problems = new ArrayDeque<>();

        WarZoneSnapshot covering(long atMs) {
            for (WarZoneSnapshot snapshot : versions.values()) {
                if (snapshot.effectiveAt(atMs)) {
                    return snapshot;
                }
            }
            return null;
        }

        Rejected rejectedCovering(long atMs) {
            for (Rejected candidate : rejected.values()) {
                if (candidate.covers(atMs)) {
                    return candidate;
                }
            }
            return null;
        }

        void recordProblem(String problem) {
            problems.addLast(problem);
            while (problems.size() > MAX_PROBLEMS_PER_PURPOSE) {
                problems.removeFirst();
            }
        }

        /**
         * 把 {@code effectiveToMs == -1}（「直到下一个版本」）落成具体终点。
         *
         * <p><b>为什么必须做</b>（2026-11-03 由端到端用例逼出来）：缓存里那份快照是<b>发布下一期之前</b>
         * 取回来的，它的终点还是 -1。下一期到达之后若不做衔接，旧版本在缓存里就变成「永远有效」，
         * 于是生效时刻查到的仍是上一期 —— 端到端表现是「预加载了但切换没发生」，
         * 而 readiness 还报 READY（最坏的一种错：不报错但用错版本）。
         *
         * <p>规则与 {@code EffectiveWindows#replacedEnd} 同源：上一版本结束在新版本起点。
         * 这里<b>不</b>抛异常（缓存不该因为存储侧数据怪而崩），起点不递增的形态记一条问题并跳过。
         */
        void reconcileOpenEnds() {
            List<WarZoneSnapshot> all = new ArrayList<>(versions.values());
            for (int i = 0; i < all.size() - 1; i++) {
                WarZoneSnapshot current = all.get(i);
                WarZoneSnapshot next = all.get(i + 1);
                if (current.effectiveToMs() != -1) {
                    continue;
                }
                if (next.effectiveFromMs() <= current.effectiveFromMs()) {
                    recordProblem("版本 v" + current.snapshotVersion() + " 与 v" + next.snapshotVersion()
                            + " 的生效起点没有递增（from=" + current.effectiveFromMs() + " / "
                            + next.effectiveFromMs() + "）：无法确定衔接点，保持原样");
                    continue;
                }
                versions.put(current.snapshotVersion(), withEnd(current, next.effectiveFromMs()));
            }
        }

        private static WarZoneSnapshot withEnd(WarZoneSnapshot snapshot, long endMs) {
            return new WarZoneSnapshot(snapshot.purpose(), snapshot.periodKey(), snapshot.snapshotVersion(),
                    snapshot.directoryVersion(), snapshot.ruleVersion(), snapshot.effectiveFromMs(), endMs,
                    snapshot.warZones(), snapshot.digest());
        }

        /** 把「为什么这个时刻没有版本」写成人能直接照做的话（不要只说「没有」）。 */
        String describeGap(long atMs) {
            List<WarZoneSnapshot> all = new ArrayList<>(versions.values());
            if (all.isEmpty()) {
                return "本地没有可用版本";
            }
            WarZoneSnapshot first = all.get(0);
            WarZoneSnapshot last = all.get(all.size() - 1);
            if (atMs < first.effectiveFromMs()) {
                return "atMs 早于已加载的最早版本 v" + first.snapshotVersion()
                        + "（生效起点 " + first.effectiveFromMs() + "）；" + describeLoaded(all);
            }
            if (last.effectiveToMs() != -1 && atMs >= last.effectiveToMs()) {
                return "atMs 晚于已加载的最后一个版本 v" + last.snapshotVersion()
                        + " 的终点 " + last.effectiveToMs()
                        + "：该周期没有发布版本（不要用上一期顶替）；" + describeLoaded(all);
            }
            WarZoneSnapshot previous = null;
            WarZoneSnapshot next = null;
            for (WarZoneSnapshot candidate : all) {
                if (candidate.effectiveFromMs() <= atMs) {
                    previous = candidate;
                } else if (next == null) {
                    next = candidate;
                }
            }
            return "atMs 落在两个版本之间的空洞：前一个 " + (previous == null ? "无"
                    : "v" + previous.snapshotVersion() + " 终点 " + previous.effectiveToMs())
                    + "，后一个 " + (next == null ? "无"
                    : "v" + next.snapshotVersion() + " 起点 " + next.effectiveFromMs());
        }

        private static String describeLoaded(List<WarZoneSnapshot> all) {
            StringBuilder text = new StringBuilder("已加载：");
            for (WarZoneSnapshot snapshot : all) {
                text.append("v").append(snapshot.snapshotVersion())
                        .append('[').append(snapshot.effectiveFromMs())
                        .append(',').append(snapshot.effectiveToMs()).append(") ");
            }
            return text.toString().trim();
        }
    }
}
