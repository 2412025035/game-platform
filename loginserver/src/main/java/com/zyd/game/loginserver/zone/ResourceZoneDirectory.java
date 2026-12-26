package com.zyd.game.loginserver.zone;

import com.zyd.game.loginserver.LoginProperties;

import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * 资源库驱动的区服目录：{@link ZoneDirectory} 的<b>带缓存实现</b>。
 *
 * <p><b>为什么缓存</b>：登录是热路径，而目录查询是三条 JDBC 查询。每次登录都查库等于把
 * 「玩家登录」变成「数据库查询」，还会在库抖动时连累登录。
 *
 * <p><b>为什么刷新失败保留旧值</b>：目录刚拉到时库里的一次网络抖动，不应该让整个登录网关
 * 变成「所有服都不存在」。首次加载失败则<b>抛</b>（启动期没有旧值可用，必须看见）。
 * 旧值可能是「刚合服的旧区号」，但合服重定向在游戏服侧还有一层（{@code user.resolveOrCreate}）。
 *
 * <p><b>并发</b>：刷新用显式锁串行（一次只让一个请求去查库），读路径只读
 * {@code volatile} 快照，不抢锁。
 */
public final class ResourceZoneDirectory implements ZoneDirectory {

    private final ResourceZoneLoader loader;
    private final LongSupplier clock;
    private final long refreshMs;
    /**
     * 刷新互斥：一次只让一个请求去查库（读路径不抢锁，只读 volatile 快照）。
     */
    private final ReentrantLock refreshLock = new ReentrantLock();
    private volatile LoadedZones snapshot;
    private volatile long loadedAt;

    /**
     * @param loader    资源库读取器
     * @param clock     毫秒时钟（用例固定时间）
     * @param refreshMs 刷新间隔（毫秒，必须为正）
     */
    public ResourceZoneDirectory(ResourceZoneLoader loader, LongSupplier clock, long refreshMs) {
        this.loader = Objects.requireNonNull(loader, "loader");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (refreshMs <= 0) {
            throw new IllegalArgumentException("目录刷新间隔必须为正（毫秒）：" + refreshMs);
        }
        this.refreshMs = refreshMs;
    }

    /**
     * 构造期时钟版本（生产代码用）。
     */
    public static ResourceZoneDirectory of(ResourceZoneLoader loader, Clock clock, long refreshMs) {
        return new ResourceZoneDirectory(loader, clock::millis, refreshMs);
    }

    @Override
    public List<LoginProperties.Zone> all() {
        return current().zones();
    }

    @Override
    public Optional<LoginProperties.Zone> find(int zoneId) {
        for (LoginProperties.Zone zone : current().zones()) {
            if (zone.zoneId() == zoneId) {
                return Optional.of(zone);
            }
        }
        return Optional.empty();
    }

    @Override
    public Optional<ZoneRoute> route(int zoneId) {
        return current().route(zoneId);
    }

    @Override
    public java.util.Set<Integer> registerFullZoneIds() {
        return current().registerFullZoneIds();
    }

    /**
     * 包括只出现在合服记录里的老区：就绪检查不能只看当前展示列表。
     */
    public boolean allRoutesHavePeers() {
        return current().routes().values().stream().noneMatch(ZoneRoute::peerMissing);
    }

    private LoadedZones current() {
        LoadedZones cached = snapshot;
        long now = clock.getAsLong();
        if (cached != null && now - loadedAt < refreshMs) {
            return cached;
        }
        return refresh(now);
    }

    private LoadedZones refresh(long now) {
        refreshLock.lock();
        try {
            // 双重检查：等锁期间别的线程可能已经刷过。
            LoadedZones cached = snapshot;
            if (cached != null && now - loadedAt < refreshMs) {
                return cached;
            }
            LoadedZones fresh;
            try {
                fresh = loader.loadSnapshot(now);
            } catch (RuntimeException e) {
                if (cached == null) {
                    throw e;
                }
                // 保留旧值，并把下次刷新推迟一个周期，避免每个请求都去打已经挂掉的库。
                loadedAt = now;
                return cached;
            }
            snapshot = fresh;
            loadedAt = now;
            return fresh;
        } finally {
            refreshLock.unlock();
        }
    }
}
