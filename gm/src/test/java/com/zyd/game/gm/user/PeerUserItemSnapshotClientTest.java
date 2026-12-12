package com.zyd.game.gm.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.zyd.game.misc.item.ItemType;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallServer;
import com.zyd.game.rpc.peer.contract.PeerBindings;
import com.zyd.game.rpc.useritem.ItemSnapshotReply;
import com.zyd.game.rpc.useritem.ItemSnapshotRequest;
import com.zyd.game.rpc.useritem.UserItemCalls;
import com.zyd.game.rpc.useritem.UserItemContract;

/** 快照新字段经真实 loopback RPC 后仍能完整映射到 GM 视图。 */
class PeerUserItemSnapshotClientTest {

    private RpcServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void mapsRevisionOnlineAndExistence() {
        UserItemContract implementation = request -> new ItemSnapshotReply(request.userId(),
                ItemSnapshotReply.SOURCE_OWNER, 1234L, 9L,
                ItemSnapshotReply.REVISION_SCOPE_CACHE, false, true,
                List.of(new ItemSnapshotReply.Row(ItemType.CURRENCY, 1, 500L)));
        Map<String, PeerCallHandler> handlers = PeerBindings.bind(UserItemContract.class,
                implementation, UserItemCalls.codecs());
        server = RpcServer.start(0, new PeerCallServer(handlers).bind());

        UserItemView view = new PeerUserItemClient("127.0.0.1", server.port(), 3_000L, "")
                .snapshot(7L);

        assertEquals(ItemSnapshotReply.SOURCE_OWNER, view.source());
        assertEquals(1234L, view.readAtMs());
        assertEquals(9L, view.revision());
        assertEquals("cache", view.revisionScope());
        assertFalse(view.online());
        assertTrue(view.userExists());
        assertEquals("currency", view.rows().get(0).type());
    }
}
