package com.zyd.game.misc.config;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>包状态配置缓存</b>：{@code PackageStateConfig} 表的只读快照（{@code envId_packageId_version → 配置}），带周期刷新。
 *
 * <p><b>只有 {@code IsUsing = 1} 的行进缓存</b>（与外部实现一致）。所以"查不到"有两种含义：
 * 这条配置不存在，<b>或者</b>它存在但没启用 —— 调用方拿到的都是 {@code null}。
 * 排查时先看表里那一行是不是 {@code IsUsing=0}，别直接怀疑缓存没刷新。
 *
 * <p><b>列顺序是本类的契约</b>：{@link #SELECT_ALL_SQL} 里写的列顺序必须与
 * {@link PackageStateConfig#fromRow} 的读取顺序一致。改 SQL 时必须同步改 {@code fromRow}，
 * 否则不会报错，只会把标签读串（例如把 {@code HiddenZoneTags} 当成 {@code DenyZoneTags}）。
 *
 * <p><b>并发</b>：快照 {@code volatile} 且不可变，整体替换；刷新与调度起停用 {@link ReentrantLock}
 * 串行化（本模块禁用 {@code synchronized}）。读路径不加锁。
 *
 * <p><b>边界</b>：只读。不写表、不校验标签之间的冲突（那是发布流程的事）。
 */
public final class PackageStateConfigCache {

    /**
     * 列顺序与 {@link PackageStateConfig#fromRow} 一一对应，<b>不要调换</b>：
     * {@code EnvId, PackageId, Version, AllowedZoneTags, HiddenZoneTags, DenyZoneTags,
     * AllowedNoticeTags, HiddenNoticeTags, DenyNoticeTags, IsUsing}。
     */
    public static final String SELECT_ALL_SQL = "SELECT EnvId, PackageId, Version,"
            + " AllowedZoneTags, HiddenZoneTags, DenyZoneTags,"
            + " AllowedNoticeTags, HiddenNoticeTags, DenyNoticeTags, IsUsing"
            + " FROM PackageStateConfig";

    private final ConfigRowSource rowSource;

    private final ReentrantLock reloadLock = new ReentrantLock();

    private volatile Map<String, PackageStateConfig> snapshot = Collections.emptyMap();

    private volatile RuntimeException lastReloadFailure;

    /** 刷新次数（含失败）—— 「轮数不涨」就是热更停了。 */
    private final java.util.concurrent.atomic.AtomicLong reloadCount =
            new java.util.concurrent.atomic.AtomicLong();

    /** 刷新失败次数。 */
    private final java.util.concurrent.atomic.AtomicLong reloadFailureCount =
            new java.util.concurrent.atomic.AtomicLong();

    /** 最近一次刷新结束的时刻（成功或失败都更新）。 */
    private volatile long lastReloadFinishedAtMS;

    private volatile ReloadScheduler.Handle reloadHandle;

    public PackageStateConfigCache(ConfigRowSource rowSource) {
        this.rowSource = Objects.requireNonNull(rowSource, "rowSource");
    }

    /**
     * 重新读一遍并整体替换快照。
     *
     * @return 生效配置的条数（不含 {@code IsUsing=0} 的行）
     * @throws RuntimeException 读库失败时原样抛出，<b>旧快照保持不变</b>
     */
    public int reload() {
        reloadLock.lock();
        reloadCount.incrementAndGet();
        try {
            Map<String, PackageStateConfig> loaded = new TreeMap<String, PackageStateConfig>();
            List<List<String>> rows = rowSource.query(SELECT_ALL_SQL);
            if (rows == null) {
                throw new IllegalStateException("<PackageStateConfigCache> 数据来源返回 null（契约要求空表时返回空列表）");
            }
            for (List<String> row : rows) {
                PackageStateConfig config = PackageStateConfig.fromRow(row);
                if (config.isUsing()) {
                    loaded.put(config.key(), config);
                }
            }
            this.snapshot = Collections.unmodifiableMap(loaded);
            this.lastReloadFailure = null;
            return loaded.size();
        } catch (RuntimeException e) {
            this.lastReloadFailure = e;
            reloadFailureCount.incrementAndGet();
            throw e;
        } finally {
            lastReloadFinishedAtMS = System.currentTimeMillis();
            reloadLock.unlock();
        }
    }

    /** 启动周期刷新（先 reload 再调度，理由同 {@link CommonConfigCache#startReloadScheduler}）。 */
    public void startReloadScheduler(ReloadScheduler scheduler, long periodSeconds) {
        Objects.requireNonNull(scheduler, "scheduler");
        if (periodSeconds <= 0) {
            throw new IllegalArgumentException("<PackageStateConfigCache> periodSeconds 必须 > 0，实际 " + periodSeconds);
        }
        reload();
        reloadLock.lock();
        try {
            cancelHandleQuietly();
            this.reloadHandle = scheduler.scheduleWithFixedDelay(this::reloadQuietly, periodSeconds);
        } finally {
            reloadLock.unlock();
        }
    }

    /** 停止周期刷新；<b>幂等</b>。 */
    public void stopReloadScheduler() {
        reloadLock.lock();
        try {
            cancelHandleQuietly();
        } finally {
            reloadLock.unlock();
        }
    }

    private void cancelHandleQuietly() {
        if (reloadHandle != null) {
            try {
                reloadHandle.cancel();
            } finally {
                reloadHandle = null;
            }
        }
    }

    private void reloadQuietly() {
        try {
            reload();
        } catch (RuntimeException ignored) {
            // 失败原因记在 lastReloadFailure 上；见 CommonConfigCache#reloadQuietly 的说明
        }
    }

    public RuntimeException lastReloadFailure() {
        return lastReloadFailure;
    }

    /** 刷新次数（含失败）。 */
    public long getReloadCount() {
        return reloadCount.get();
    }

    /** 刷新失败次数。 */
    public long getReloadFailureCount() {
        return reloadFailureCount.get();
    }

    /** 最近一次刷新结束的时刻（毫秒，成功或失败都更新）；从未刷新过为 0。 */
    public long getLastReloadFinishedAtMS() {
        return lastReloadFinishedAtMS;
    }

    /** 一行状态串（与 {@link CommonConfigCache#status()} 同格式）。 */
    public String status() {
        RuntimeException failure = lastReloadFailure;
        return "rounds=" + reloadCount.get()
                + " failures=" + reloadFailureCount.get()
                + " lastFinishedAtMS=" + lastReloadFinishedAtMS
                + (failure == null ? "" : " lastFailure=" + failure.getClass().getSimpleName());
    }

    /**
     * 按 {@code (envId, packageId, version)} 查；没有这条配置、或它没启用，都返回 {@code null}。
     *
     * @param packageId 包 id（数据库里是 {@code int}，这里按字符串比对，<b>不要带前导零</b>）
     */
    public PackageStateConfig getPackageStateConfig(int envId, String packageId, String version) {
        return snapshot.get(PackageStateConfig.buildKey(envId, packageId, version));
    }

    /** 按 {@link PackageStateConfig#buildKey} 拼出的键查；没命中返回 {@code null}。 */
    public PackageStateConfig getPackageStateConfig(String key) {
        return snapshot.get(key);
    }

    /** 全部生效配置（不可变、按键字典序）；给诊断/管理命令用。 */
    public Map<String, PackageStateConfig> getAllPackStateConfigMap() {
        return snapshot;
    }
}
