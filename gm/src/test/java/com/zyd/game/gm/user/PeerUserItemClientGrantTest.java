package com.zyd.game.gm.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.PeerCallServer;
import com.zyd.game.rpc.peer.contract.PeerBindings;
import com.zyd.game.rpc.useritem.ItemGrantReply;
import com.zyd.game.rpc.useritem.ItemGrantRequest;
import com.zyd.game.rpc.useritem.UserItemCalls;
import com.zyd.game.rpc.useritem.UserItemGrantContract;

/**
 * GM 侧发放客户端的<b>真实 loopback 端到端</b>：客户端 → gRPC → 契约绑定 → 实现。
 *
 * <p>这段链上真正容易坏的是「应答字节 → {@link GmItemGrantView}」与「对端拒绝 → 抛什么」。
 * 只测 codec（{@code ItemGrantCodecTest}）或只测服务端处理器（{@code PeerItemGrantOperationTest}）
 * 都盖不到它：前者不知道业务语义，后者不走真实传输。
 *
 * <p><b>三种结论必须分开</b>（混起来的后果写在 {@link UserItemGrantClient} 的注释里）：
 * 对端回了应答（含业务拒绝）→ 返回视图；对端在业务之前拒绝 → 抛 {@code ITEM_PEER_REJECTED}；
 * 连不上 → 抛 {@code ITEM_PEER_UNREACHABLE}。
 */
class PeerUserItemClientGrantTest {

    private RpcServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.close();
        }
    }

    /** 起一个只实现 {@code user.item.grant} 的服务端，返回它的端口。 */
    private int startServer(UserItemGrantContract implementation) {
        Map<String, PeerCallHandler> handlers = PeerBindings.bind(UserItemGrantContract.class,
                implementation, UserItemCalls.grantCodecs());
        server = RpcServer.start(0, new PeerCallServer(handlers).bind());
        return server.port();
    }

    private static List<GmItemCommand.Row> oneRow() {
        return List.of(new GmItemCommand.Row("currency", 1, 500));
    }

    @Test
    void committedReplyRoundTripsThroughTheWire() {
        int port = startServer(request -> new ItemGrantReply(request.commandId(),
                ItemGrantReply.OUTCOME_COMMITTED, "SUCCESS", "", 43L));

        GmItemGrantView view = new PeerUserItemClient("127.0.0.1", port, 3_000L, "")
                .grant("gm-1", 7L, "GM_GRANT", "alice", oneRow());

        assertEquals("gm-1", view.commandId(), "应答要回显命令身份，否则并发命令对不上号");
        assertEquals(GmItemGrantView.OUTCOME_COMMITTED, view.outcome());
        assertEquals("SUCCESS", view.resultCode());
        assertEquals("", view.message());
        assertEquals(43L, view.revision(), "在线发放成功后的库存修订要随应答透传");
    }

    @Test
    void businessRejectionIsReturnedNotThrown() {
        int port = startServer(request -> new ItemGrantReply(request.commandId(),
                ItemGrantReply.OUTCOME_REJECTED, "EXCEED_LIMIT", "超出持有上限：currency:1x500", 0L));

        GmItemGrantView view = new PeerUserItemClient("127.0.0.1", port, 3_000L, "")
                .grant("gm-1", 7L, "GM_GRANT", "alice", oneRow());

        assertEquals(GmItemGrantView.OUTCOME_REJECTED, view.outcome(),
                "业务拒绝是定案结论，必须作为应答返回（抛出去会被上层记成「未定案」）");
        assertEquals("EXCEED_LIMIT", view.resultCode());
        assertTrue(view.message().contains("上限"));
    }

    @Test
    void rejectionBeforeBusinessBecomesPeerRejected() {
        int port = startServer(request -> {
            throw new PeerCallRejectedException("ITEM_SERVICE_NOT_AVAILABLE", "本进程未装配物品写服务");
        });

        UserItemUnavailableException error = assertThrows(UserItemUnavailableException.class,
                () -> new PeerUserItemClient("127.0.0.1", port, 3_000L, "")
                        .grant("gm-1", 7L, "GM_GRANT", "alice", oneRow()));

        assertEquals(UserItemUnavailableException.REASON_REJECTED, error.reason());
        assertTrue(error.getMessage().contains("ITEM_SERVICE_NOT_AVAILABLE"), error.getMessage());
    }

    @Test
    void peerExecutionFailureIsUnreachableLikeUnknown() {
        // 对端处理器抛异常 → PeerStatus.FAILED。请求已经到达，可能已经执行：
        // 不能报成「业务拒绝」（那会被记成确定没执行，然后换 id 重发 → 多发）。
        int port = startServer(request -> {
            throw new IllegalStateException("写库失败");
        });

        UserItemUnavailableException error = assertThrows(UserItemUnavailableException.class,
                () -> new PeerUserItemClient("127.0.0.1", port, 3_000L, "")
                        .grant("gm-1", 7L, "GM_GRANT", "alice", oneRow()));

        assertEquals(UserItemUnavailableException.REASON_PEER_FAILED, error.reason());
        assertTrue(error.getMessage().contains("不要换 id 重发"), error.getMessage());
    }

    @Test
    void unreachablePeerIsUnreachableNotRejected() {
        // 关掉的端口：请求一定没到达，但对调用方来说「没拿到应答」与超时同类 —— 都记未定案。
        int port = startServer(request -> new ItemGrantReply(request.commandId(),
                ItemGrantReply.OUTCOME_COMMITTED, "SUCCESS", "", 0L));
        server.close();
        server = null;

        UserItemUnavailableException error = assertThrows(UserItemUnavailableException.class,
                () -> new PeerUserItemClient("127.0.0.1", port, 1_000L, "")
                        .grant("gm-1", 7L, "GM_GRANT", "alice", oneRow()));

        assertEquals(UserItemUnavailableException.REASON_UNREACHABLE, error.reason());
        assertTrue(error.getMessage().contains("不要换 id 重发"), error.getMessage());
    }

    @Test
    void requestCarriesOperatorAndItemsToTheOwner() {
        // 操作员必须真的到达所有者：少了它，对端审计只能追到「某台机器发过这条命令」。
        StringBuilder seen = new StringBuilder();
        int port = startServer((ItemGrantRequest request) -> {
            seen.append(request.operator()).append('|').append(request.userId()).append('|')
                    .append(request.reason()).append('|').append(request.items().size()).append('|')
                    .append(request.items().get(0).type()).append(':')
                    .append(request.items().get(0).defineId()).append('x')
                    .append(request.items().get(0).amount());
            return new ItemGrantReply(request.commandId(), ItemGrantReply.OUTCOME_COMMITTED,
                    "SUCCESS", "", 0L);
        });

        new PeerUserItemClient("127.0.0.1", port, 3_000L, "")
                .grant("gm-1", 7L, "GM_GRANT", "alice", oneRow());

        assertEquals("alice|7|GM_GRANT|1|currency:1x500", seen.toString());
    }
}
