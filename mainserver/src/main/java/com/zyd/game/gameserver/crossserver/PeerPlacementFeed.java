package com.zyd.game.gameserver.crossserver;

import java.util.Objects;
import java.util.Optional;

import com.zyd.game.misc.warzone.placement.NodeDirectory;
import com.zyd.game.misc.warzone.placement.PlacementSnapshot;
import com.zyd.game.rpc.warzone.PlacementQueryClient;

/**
 * 用控制面的 gRPC 客户端实现 {@link CrossServerRouterGateway.PlacementFeed}。
 *
 * <p>只做「查一次、转成领域对象」；缓存与刷新节奏由网关负责（它才知道调用频率）。客户端线程安全。
 */
final class PeerPlacementFeed implements CrossServerRouterGateway.PlacementFeed, AutoCloseable {

    private final PlacementQueryClient client;

    PeerPlacementFeed(String host, int port, long deadlineMs) {
        this.client = PlacementQueryClient.connect(host, port, deadlineMs);
    }

    @Override
    public Optional<PlacementSnapshot> latest(String purpose, long snapshotVersion) {
        Objects.requireNonNull(purpose, "purpose");
        if (snapshotVersion <= 0) {
            throw new IllegalArgumentException("snapshotVersion 必须为正：" + snapshotVersion);
        }
        return client.placement(purpose, snapshotVersion, 0L);
    }

    @Override
    public NodeDirectory directory() {
        return new NodeDirectory(client.nodeDirectory(""));
    }

    @Override
    public void close() {
        client.close();
    }
}
