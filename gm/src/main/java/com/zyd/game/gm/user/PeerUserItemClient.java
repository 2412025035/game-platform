package com.zyd.game.gm.user;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.useritem.ItemSnapshotCodec;
import com.zyd.game.rpc.useritem.ItemSnapshotReply;
import com.zyd.game.rpc.useritem.ItemSnapshotRequest;
import com.zyd.game.rpc.useritem.UserItemCalls;

/**
 * 经互调层向<b>用户所有者</b>要一份物品快照。
 *
 * <p><b>每次调用新建客户端、用完关闭</b>：与 {@code mainserver} 里出站调用的做法一致。
 * 管理端调用频率极低（人工点击），复用长连接只会多一个需要维护的连接状态；
 * 换来的是「对端重启后 GM 不用重启」。
 *
 * <p><b>不重试</b>：这是读操作，重试看起来无害，但会把「对端慢」变成「页面转圈更久」。
 * 失败就把原因报上去，由人决定要不要再点一次。写操作将来才需要幂等重试，
 * 而那是完全不同的设计（见 {@code reliable-delivery-design-2026-11-24.md}）。
 *
 * <p><b>并发</b>：无状态（每次调用自建客户端），可被并发使用。
 */
public final class PeerUserItemClient implements UserItemClient {

    private final String host;

    private final int port;

    private final long deadlineMs;

    private final String token;

    private final ItemSnapshotCodec codec = new ItemSnapshotCodec();

    /**
     * @param host       对端地址
     * @param port       对端互调端口
     * @param deadlineMs 单次调用超时（必须为正：不提供「无限等」）
     * @param token      出站口令；空串 = 不带（对端配了口令时会拒绝）
     */
    public PeerUserItemClient(String host, int port, long deadlineMs, String token) {
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("host 不能为空");
        }
        if (port <= 0 || port > 65535) {
            throw new IllegalArgumentException("port 非法：" + port);
        }
        if (deadlineMs <= 0) {
            throw new IllegalArgumentException("deadlineMs 必须为正：" + deadlineMs);
        }
        this.host = host;
        this.port = port;
        this.deadlineMs = deadlineMs;
        this.token = token == null ? "" : token.trim();
    }

    @Override
    public UserItemView snapshot(long userId) {
        byte[] request = codec.encodeRequest(new Object[] {new ItemSnapshotRequest(userId)});
        Map<String, String> context = token.isEmpty() ? Map.of() : Map.of("token", token);
        PeerCallReply reply;
        try (PeerCallClient client = PeerCallClient.connect(host, port, deadlineMs)) {
            reply = client.call(UserItemCalls.OPERATION, context, request);
        } catch (Exception e) {
            // 连不上、超时、握手失败都归到这里：都不是「没有物品」。
            throw new UserItemUnavailableException(UserItemUnavailableException.REASON_UNREACHABLE,
                    "连不上用户所有者 " + host + ":" + port + "（" + e.getMessage() + "）", e);
        }
        if (!reply.ok()) {
            // 对端明确拒绝（例如它没配物品库，或口令不对）：原因码要原样带出去。
            throw new UserItemUnavailableException(UserItemUnavailableException.REASON_REJECTED,
                    "对端拒绝：" + reply.status() + " " + reply.reason() + " " + reply.message(), null);
        }
        ItemSnapshotReply snapshot = (ItemSnapshotReply) codec.decodeReply(reply.payload());
        List<UserItemView.Row> rows = new ArrayList<>(snapshot.rows().size());
        for (ItemSnapshotReply.Row row : snapshot.rows()) {
            rows.add(new UserItemView.Row(row.type().storageName(), row.defineId(), row.amount()));
        }
        return new UserItemView(snapshot.userId(), snapshot.source(), snapshot.readAtMs(), rows);
    }
}
