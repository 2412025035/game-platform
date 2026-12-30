package com.zyd.game.loginserver.zone;

import com.zyd.game.loginserver.LoginProperties;

import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * 资源库驱动的区服目录：{@link ZoneDirectory} 的<b>带缓存实现</b>（M2 终态）。
 *
 * <p><b>为什么缓存</b>：登录是热路径，而目录查询是一次多表 JDBC 查询。每次登录都查库等于把
 * 「玩家登录」变成「数据库查询」，还放大了库抖动的影响。
 *
 * <p><b>为什么刷新失败保留旧值、但超 TTL 必须 fail-closed</b>：库刚拉到时的瞬时抖动不该让
 * 整个登录网关门全关；但控制面路由快照超 TTL 后不能再以旧 peer 选路（双主与混桌的源头），
 * 所有路由必须变成显式不可用（{@code allRoutesHavePeers()} 随之为 false），绝不回落静态 peer。
 * 首次加载失败则直接抛（启动期没有旧值可用，必须让进程启动失败）。
 *
 * <p><b>并发</b>：刷新用显式锁串行（一次只让一个请求去查库），读路径只读 volatile 快照。
 */
public final class ResourceZoneDirectory implements ZoneDirectory {

    private final ResourceZoneLoader loader;
    private final LongSupplier clock;
    private final long refreshMs;
    private final ReentrantLock refreshLock = new ReentrantLock();
    private volatile LoadedZones snapshot;
    /** 最近一次成功加载时刻；用于 TTL 超期判定（刷新失败不能用它重置）。 */
    private volatile long loadedAt;
    /** 最近一次刷新尝试时刻；用于刷新增速。 */
    private volatile long attemptedAt;
    private volatile boolean attempted;

    public ResourceZoneDirectory(ResourceZoneLoader loader, LongSupplier clock, long refreshMs) {
        this.loader = Objects.requireNonNull(loader, "loader");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (refreshMs <= 0) {
            throw new IllegalArgumentException("目录刷新间隔必须为正（毫秒）：" + refreshMs);
        }
        this.refreshMs = refreshMs;
    }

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
    public Set<Integer> registerFullZoneIds() {
        return current().registerFullZoneIds();
    }

    @Override
    public long routeVersion() {
        return current().routeVersion();
    }

    /**
     * 包括只出现在合服记录里的老区：就绪检查不能只看当前展示列表。
     * 控制面快照超 TTL 或任一单元不可用（DRAINING/FENCED/HELD/缺行）时为 false。
     */
    public boolean allRoutesHavePeers() {
        return current().routes().values().stream().allMatch(ZoneRoute::available);
    }

    /** 当前快照（启动期就绪断言与排障使用；超 TTL 时返回 fail-closed 视图）。 */
    public LoadedZones currentSnapshot() {
        return current();
    }

    private LoadedZones current() {
        LoadedZones cached = snapshot;
        long now = clock.getAsLong();
        if (cached != null && attempted && now - attemptedAt < refreshMs) {
            return failClosedIfExpired(cached, now);
        }
        return refresh(now);
    }

    private LoadedZones failClosedIfExpired(LoadedZones cached, long now) {
        if (cached.ttlMs() > 0 && now - loadedAt >= cached.ttlMs()) {
            return cached.withRoutesUnavailable();
        }
        return cached;
    }

    private LoadedZones refresh(long now) {
        refreshLock.lock();
        try {
            LoadedZones cached = snapshot;
            if (cached != null && attempted && now - attemptedAt < refreshMs) {
                return failClosedIfExpired(cached, now);
            }
            LoadedZones fresh;
            try {
                fresh = loader.loadSnapshot(now);
            } catch (RuntimeException e) {
                if (cached == null) {
                    throw e;
                }
                // 保留旧值并把下次刷新推迟一个周期，避免每个请求都去打挂掉的库；
                // loadedAt 不更新，超 TTL 后旧值自动 fail-closed。
                attemptedAt = now;
                attempted = true;
                return failClosedIfExpired(cached, now);
            }
            snapshot = fresh;
            loadedAt = now;
            attemptedAt = now;
            attempted = true;
            return fresh;
        } finally {
            refreshLock.unlock();
        }
    }
}