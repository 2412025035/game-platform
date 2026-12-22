package com.zyd.game.gm.user;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerStatus;
import com.zyd.game.rpc.useritem.ItemGrantCodec;
import com.zyd.game.rpc.useritem.ItemGrantConfirmation;
import com.zyd.game.rpc.useritem.ItemGrantReply;
import com.zyd.game.rpc.useritem.ItemGrantRequest;
import com.zyd.game.rpc.useritem.ItemPreviewCodec;
import com.zyd.game.rpc.useritem.ItemPreviewReply;
import com.zyd.game.rpc.useritem.ItemPreviewRequest;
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
public final class PeerUserItemClient implements UserItemClient, UserItemGrantClient, UserItemPreviewClient {

    private final String host;

    private final int port;

    private final long deadlineMs;

    private final String token;

    private final ItemSnapshotCodec codec = new ItemSnapshotCodec();

    private final ItemGrantCodec grantCodec = new ItemGrantCodec();

    private final ItemPreviewCodec previewCodec = new ItemPreviewCodec();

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
        return new UserItemView(snapshot.userId(), snapshot.source(), snapshot.readAtMs(),
                snapshot.revision(), snapshot.revisionScope(), snapshot.online(),
                snapshot.userExists(), rows);
    }

    /**
     * 发放物品。
     *
     * <p><b>两种失败必须分开</b>：
     * <ul>
     *   <li>对端回了应答（含被业务拒绝）→ 正常返回，由 {@link GmItemGrantView#outcome()} 表达；</li>
     *   <li>没拿到应答（连不上、超时、握手失败）→ 抛 {@code ITEM_PEER_UNREACHABLE}。
     *       这时请求<b>可能已经到达</b>，上游要记成「未定案」，按原 {@code commandId} 再查，
     *       不能换 id 重发。</li>
     * </ul>
     * 对端在传输层明确拒绝（{@code BAD_REQUEST} / {@code BAD_TOKEN} /
     * {@code ITEM_SERVICE_NOT_AVAILABLE}）归到 {@code ITEM_PEER_REJECTED}：那几种拒绝都发生在
     * 业务之前，确定没有执行。
     */
    @Override
    public GmItemGrantView grant(String commandId, long userId, String reason, String operator,
                                 List<GmItemCommand.Row> items) {
        return grant(commandId, userId, reason, operator, items, null);
    }

    /**
     * 带审批冻结上下文的发放。
     *
     * <p>{@code confirmation} 非空时走请求 v2：游戏服在<b>首次执行</b>前复核定义摘要与缓存修订，
     * 不符就拒绝执行 —— 这正是「审批后定义被改」的残余漏洞的补丁。
     *
     * @param confirmation 审批行冻结的上下文；{@code null} = 免审批或旧调用
     */
    @Override
    public GmItemGrantView grant(String commandId, long userId, String reason, String operator,
                                 List<GmItemCommand.Row> items, ItemGrantConfirmation confirmation) {
        List<ItemGrantRequest.Row> rows = new ArrayList<>(items.size());
        for (GmItemCommand.Row row : items) {
            rows.add(new ItemGrantRequest.Row(row.type(), row.defineId(), row.amount()));
        }
        byte[] payload = grantCodec.encodeRequest(new Object[] {
                new ItemGrantRequest(commandId, userId, reason, operator, rows, confirmation)});
        Map<String, String> context = token.isEmpty() ? Map.of() : Map.of("token", token);
        PeerCallReply reply;
        try (PeerCallClient client = PeerCallClient.connect(host, port, deadlineMs)) {
            reply = client.call(UserItemCalls.OPERATION_GRANT, context, payload);
        } catch (Exception e) {
            throw new UserItemUnavailableException(UserItemUnavailableException.REASON_UNREACHABLE,
                    "连不上用户所有者 " + host + ":" + port + "（" + e.getMessage()
                            + "）；请求可能已到达，按原 commandId 再查，不要换 id 重发", e);
        }
        if (!reply.ok()) {
            // 必须按结论分开：REJECTED / INVALID_ARGUMENT / UNSUPPORTED 都发生在业务之前
            // （确定没执行）；FAILED 是「对端执行时抛了异常」，请求已经到达，可能已经执行。
            // 把后者说成「没执行」会让上游换 id 重发 → 重复发放。
            if (reply.status() == PeerStatus.FAILED) {
                throw new UserItemUnavailableException(UserItemUnavailableException.REASON_PEER_FAILED,
                        "对端执行发放时失败（" + reply.message() + "）：结果未知，按原 commandId 重查，"
                                + "不要换 id 重发", null);
            }
            throw new UserItemUnavailableException(UserItemUnavailableException.REASON_REJECTED,
                    "对端在业务之前拒绝：" + reply.status() + " " + reply.reason() + " " + reply.message(),
                    null);
        }
        ItemGrantReply decoded = (ItemGrantReply) grantCodec.decodeReply(reply.payload());
        return new GmItemGrantView(decoded.commandId(), decoded.outcome(), decoded.resultCode(),
                decoded.message(), decoded.revision());
    }

    /**
     * 预览一次发放（只读演算）。
     *
     * <p>失败一律抛 {@link UserItemUnavailableException}：审批要冻结定义摘要，
     * 拿不到就<b>不能</b>当成「定义没变」。
     */
    @Override
    public UserItemPreviewView preview(long userId, String reason, List<GmItemCommand.Row> items) {
        List<ItemPreviewRequest.Row> rows = new ArrayList<>(items.size());
        for (GmItemCommand.Row row : items) {
            rows.add(new ItemPreviewRequest.Row(row.type(), row.defineId(), row.amount()));
        }
        byte[] payload = previewCodec.encodeRequest(new Object[] {
                new ItemPreviewRequest(userId, reason, rows)});
        Map<String, String> context = token.isEmpty() ? Map.of() : Map.of("token", token);
        PeerCallReply reply;
        try (PeerCallClient client = PeerCallClient.connect(host, port, deadlineMs)) {
            reply = client.call(UserItemCalls.OPERATION_PREVIEW, context, payload);
        } catch (Exception e) {
            throw new UserItemUnavailableException(UserItemUnavailableException.REASON_UNREACHABLE,
                    "连不上用户所有者 " + host + ":" + port + "（" + e.getMessage() + "）", e);
        }
        if (!reply.ok()) {
            // 预览是只读的：对端拒绝（没装配物品服务 / 口令不对）都确定没有副作用。
            throw new UserItemUnavailableException(UserItemUnavailableException.REASON_REJECTED,
                    "对端拒绝预览：" + reply.status() + " " + reply.reason() + " " + reply.message(), null);
        }
        ItemPreviewReply decoded = (ItemPreviewReply) previewCodec.decodeReply(reply.payload());
        List<UserItemPreviewView.Row> previewRows = new ArrayList<>(decoded.rows().size());
        for (ItemPreviewReply.Row row : decoded.rows()) {
            previewRows.add(new UserItemPreviewView.Row(row.type(), row.defineId(), row.requested(),
                    row.currentAmount(), row.granted(), row.overflow(), row.policy(), row.mailed(),
                    row.convertedType(), row.convertedDefineId(), row.convertedAmount(),
                    row.convertedRemainder(), row.rejected(), row.rejectReason()));
        }
        return new UserItemPreviewView(decoded.outcome(), decoded.resultCode(), decoded.message(),
                decoded.online(), decoded.deliveryPath(), decoded.cacheInstanceId(), decoded.cacheRevision(),
                decoded.definitionDigest(), previewRows, decoded.mailNotice());
    }
}
