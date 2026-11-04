package com.zyd.game.misc.warzone.sync;

import java.util.Objects;
import java.util.Optional;

import com.zyd.game.misc.warzone.WarZoneSnapshot;

/**
 * 刷新驱动器：把来源的最新版本拉进 {@link WarZoneNodeCache}，然后报告就绪结论。
 *
 * <p><b>它不决定「多久拉一次」</b>：任务书 W03 剩余的「调度器落地形态」还没定
 * （Quartz / 计划任务 / 外部 cron）。本类只提供「拉一次」这个动作，调用方可以是定时器、
 * 可以是活动开始前的显式预热、也可以是管理命令。把周期写进这里等于把一个还没定的部署
 * 方案固定进领域库。
 *
 * <p><b>为什么要拉「最新」而不是「当前生效」</b>：§8.5 要求节点提前预加载未来结果。
 * 只拉当前生效版本的话，版本切换那一刻节点手上没有新版本，只能要么用旧的（错）
 * 要么现算（更错，与权威结果不一致）。
 *
 * <p><b>并发</b>：本类无状态（协作者都必须线程安全），可被多线程共享；
 * 同一个用途被并发刷新是安全的（缓存按版本去重），只是多花一次网络往返。
 */
public final class WarZoneSync {

    private final WarZoneSnapshotSource source;
    private final WarZoneNodeCache cache;

    public WarZoneSync(WarZoneSnapshotSource source, WarZoneNodeCache cache) {
        this.source = Objects.requireNonNull(source, "source");
        this.cache = Objects.requireNonNull(cache, "cache");
    }

    /**
     * 拉一次最新版本。
     *
     * @param purpose 用途
     * @param atMs    这次刷新关心的时刻（只影响报告里的就绪判定，不影响拉什么）
     */
    public SyncReport pull(String purpose, long atMs) {
        Objects.requireNonNull(purpose, "purpose");
        Optional<WarZoneSnapshot> fetched;
        try {
            fetched = source.latest(purpose);
        } catch (RuntimeException e) {
            // 传输故障折成「没发布」会让节点带着旧数据继续跑而没人知道 —— 必须分开报告。
            return new SyncReport(purpose, atMs, SyncReport.Outcome.FAILED, 0L,
                    cache.readiness(purpose, atMs), describe(e));
        }
        if (fetched.isEmpty()) {
            return new SyncReport(purpose, atMs, SyncReport.Outcome.NOTHING_PUBLISHED, 0L,
                    cache.readiness(purpose, atMs), "");
        }
        WarZoneSnapshot snapshot = fetched.get();
        boolean applied = cache.apply(snapshot);
        return new SyncReport(purpose, atMs,
                applied ? SyncReport.Outcome.UPDATED : SyncReport.Outcome.UNCHANGED,
                snapshot.snapshotVersion(), cache.readiness(purpose, atMs), "");
    }

    /**
     * 取一个<b>指定版本</b>（跨服 / 延迟启动的活动按固定版本启动时用）。
     *
     * <p>本地有就直接用本地，没有再向来源取一次并存入缓存。
     *
     * <p><b>返回空有两种原因</b>：来源没有这个版本，或取到的那份<b>没通过摘要校验</b>
     * （后者会被拒绝，见 {@link WarZoneNodeCache#problems}）。两种情况都不把数据交出去 ——
     * 交付一份摘要不符的快照，调用方无从判断它是坏的。
     */
    public Optional<WarZoneSnapshot> pullVersion(String purpose, long snapshotVersion) {
        Objects.requireNonNull(purpose, "purpose");
        Optional<WarZoneSnapshot> cached = cache.version(purpose, snapshotVersion);
        if (cached.isPresent()) {
            return cached;
        }
        Optional<WarZoneSnapshot> fetched = source.version(purpose, snapshotVersion);
        fetched.ifPresent(cache::apply);
        return cache.version(purpose, snapshotVersion);
    }

    private static String describe(RuntimeException e) {
        String message = e.getMessage();
        return e.getClass().getSimpleName() + (message == null ? "" : " - " + message);
    }
}
