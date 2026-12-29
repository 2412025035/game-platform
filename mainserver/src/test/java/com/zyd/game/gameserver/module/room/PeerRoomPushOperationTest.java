package com.zyd.game.gameserver.module.room;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.zyd.game.gameserver.compat.PbResponseSender;
import com.zyd.game.misc.room.core.RoomCommands;
import com.zyd.game.protobuf.support.Message;
import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerResult;

/**
 * {@link PeerRoomPushOperation}：通道 C 的入站推送转会话发送。
 *
 * <p>只测「取用户、解析、发送」的判定，不拉起真实 gRPC 与描述符池：
 * 载荷用空的/随手的字节，解析失败必须被丢弃而不是抛异常。
 */
public class PeerRoomPushOperationTest {

    private final List<String> sent = new ArrayList<>();

    private final PbResponseSender sender = (cmd, message, target) ->
            sent.add(cmd + "@" + target.getSessionIdKey());

    /** 最小会话标识：只实现发送路径用到的 id。 */
    private static com.zyd.game.engine.api.session.SessionIdentifier identifier(int id) {
        return new com.zyd.game.engine.api.session.SessionIdentifier() {
            @Override
            public Integer getSessionIdKey() {
                return id;
            }

            @Override
            public long getRegisterTimeNS() {
                return 0L;
            }

            @Override
            public String getIP() {
                return "127.0.0.1";
            }

            @Override
            public boolean identifierEquals(com.zyd.game.engine.api.session.SessionIdentifier other) {
                return other != null && Integer.valueOf(id).equals(other.getSessionIdKey());
            }
        };
    }

    @Test
    public void bindRegistersFourDownstreamCommands() {
        Map<String, ?> handlers = PeerRoomPushOperation.bind(() -> sender, List.of());
        assertEquals(4, handlers.size());
        assertTrue(handlers.containsKey(RoomCommands.STATE));
        assertTrue(handlers.containsKey(RoomCommands.SETTLEMENT));
        assertTrue(handlers.containsKey(RoomCommands.DISMISSED));
        assertTrue(handlers.containsKey(RoomCommands.ERROR));
    }

    @Test
    public void pluginPushCommandsRegisterUnderRoomGamePrefix() {
        com.zyd.game.misc.room.plugin.GamePlugin plugin = new com.zyd.game.misc.room.plugin.GamePlugin() {
            @Override
            public List<com.zyd.game.misc.room.core.RoomType> roomTypes() {
                return List.of();
            }

            @Override
            public List<com.zyd.game.misc.room.core.GameHandler> gameHandlers() {
                return List.of();
            }

            @Override
            public List<String> pushCommands() {
                return List.of("3_100", "3_101");
            }
        };
        Map<String, ?> handlers = PeerRoomPushOperation.bind(() -> sender, List.of(plugin));
        assertEquals(6, handlers.size());
        assertTrue(handlers.containsKey(PeerRoomPushOperation.GAME_PREFIX + "3_100"));
        assertTrue(handlers.containsKey(PeerRoomPushOperation.GAME_PREFIX + "3_101"));
    }

    @Test(expected = IllegalStateException.class)
    public void duplicatePluginPushCommandIsRejected() {
        com.zyd.game.misc.room.plugin.GamePlugin plugin = new com.zyd.game.misc.room.plugin.GamePlugin() {
            @Override
            public List<com.zyd.game.misc.room.core.RoomType> roomTypes() {
                return List.of();
            }

            @Override
            public List<com.zyd.game.misc.room.core.GameHandler> gameHandlers() {
                return List.of();
            }

            @Override
            public List<String> pushCommands() {
                return List.of("3_100", "3_100");
            }
        };
        PeerRoomPushOperation.bind(() -> sender, List.of(plugin));
    }

    @Test
    public void missingUserIdIsDropped() {
        PeerResult result = PeerRoomPushOperation.push(call(Map.of(), new byte[0]), RoomCommands.STATE, sender);
        assertEquals(0, result.payload().length);
        assertTrue(sent.isEmpty());
    }

    @Test
    public void nonNumericUserIdIsDropped() {
        PeerResult result = PeerRoomPushOperation.push(
                call(Map.of(PeerRoomPushOperation.CONTEXT_USER_ID, "abc"), new byte[0]),
                RoomCommands.STATE, sender);
        assertEquals(0, result.payload().length);
        assertTrue(sent.isEmpty());
    }

    @Test
    public void offlineUserIsDropped() {
        // 用一个几乎不可能在线的 id：离线时推送必须丢，而不是缓存。
        PeerResult result = PeerRoomPushOperation.push(
                call(Map.of(PeerRoomPushOperation.CONTEXT_USER_ID, "9223372036854775806"), new byte[0]),
                RoomCommands.STATE, sender);
        assertEquals(0, result.payload().length);
        assertTrue(sent.isEmpty());
    }

    @Test
    public void emptyPayloadIsDroppedBeforeSend() {
        // 解析不出消息就不该发送：空载荷是最小的一例，不依赖描述符池。
        assertFalse(PeerRoomPushOperation.decode(RoomCommands.STATE, new byte[0]).isPresent());
    }

    @Test
    public void userIdIsParsedFromContext() {
        assertEquals(42L, PeerRoomPushOperation.userIdOf(
                call(Map.of(PeerRoomPushOperation.CONTEXT_USER_ID, " 42 "), new byte[0])));
    }

    private static PeerCall call(Map<String, String> context, byte[] payload) {
        return new PeerCall(RoomCommands.STATE, context, payload);
    }

    /** 编译器占位：Message 的导入用于 decode 返回类型。 */
    @SuppressWarnings("unused")
    private static Message unused() {
        return null;
    }
}
