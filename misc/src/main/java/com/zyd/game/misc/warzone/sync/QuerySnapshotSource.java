package com.zyd.game.misc.warzone.sync;

import java.util.Objects;
import java.util.Optional;

import com.zyd.game.misc.warzone.WarZoneQuery;
import com.zyd.game.misc.warzone.WarZoneSnapshot;

/**
 * 把进程内的 {@link WarZoneQuery} 适配成刷新来源。
 *
 * <p><b>给谁用</b>：发布角色与查询角色在<b>同一个进程</b>时（受控发布进程自己也要读当前归属、
 * GM 管理进程要看发布结果），它不需要跨进程往返就能刷新自己的缓存。
 * 跨进程的游戏服走 {@code server-rpc} 的 gRPC 适配，用的是同一个 {@link WarZoneSync}。
 *
 * <p><b>为什么不在 {@code WarZoneQuery} 上直接加 {@code latest()}</b>：那个契约是三个角色共用的
 * 只读面，已经有 {@code latestFor}；刷新来源是另一件事（它可能来自网络），
 * 混进去会让「我只想查一次」的调用方被迫实现一个它不关心的接口。
 *
 * <p><b>并发</b>：不持有状态，线程安全性取决于被包装的 {@link WarZoneQuery}（契约要求线程安全）。
 */
public final class QuerySnapshotSource implements WarZoneSnapshotSource {

    private final WarZoneQuery query;

    private QuerySnapshotSource(WarZoneQuery query) {
        this.query = query;
    }

    public static QuerySnapshotSource of(WarZoneQuery query) {
        return new QuerySnapshotSource(Objects.requireNonNull(query, "query"));
    }

    @Override
    public Optional<WarZoneSnapshot> latest(String purpose) {
        return query.latestFor(purpose);
    }

    @Override
    public Optional<WarZoneSnapshot> version(String purpose, long snapshotVersion) {
        return query.versionFor(purpose, snapshotVersion);
    }
}
