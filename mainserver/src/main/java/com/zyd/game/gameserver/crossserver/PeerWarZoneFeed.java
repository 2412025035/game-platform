package com.zyd.game.gameserver.crossserver;

import java.util.Objects;
import java.util.Optional;

import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.rpc.warzone.WarZoneQueryClient;

/**
 * 用控制面的战区查询客户端实现 {@link CrossServerRouterGateway.WarZoneFeed}。
 *
 * <p>只取「最新版本」（可能是还没生效的下一期）：路由表要能提前覆盖下一期，
 * 否则换期瞬间的第一批请求会因为「本地只有上一期」而被判无归属。
 */
final class PeerWarZoneFeed implements CrossServerRouterGateway.WarZoneFeed, AutoCloseable {

    private final WarZoneQueryClient client;

    PeerWarZoneFeed(String host, int port, long deadlineMs) {
        this.client = WarZoneQueryClient.connect(host, port, deadlineMs);
    }

    @Override
    public Optional<WarZoneSnapshot> latest(String purpose) {
        Objects.requireNonNull(purpose, "purpose");
        WarZoneQueryClient.SnapshotReply reply = client.latest(purpose);
        return reply.ok() ? Optional.ofNullable(reply.snapshot()) : Optional.empty();
    }

    @Override
    public void close() {
        client.close();
    }
}
