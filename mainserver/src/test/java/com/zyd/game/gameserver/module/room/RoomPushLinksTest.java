package com.zyd.game.gameserver.module.room;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.Test;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.misc.room.core.GameCommand;
import com.zyd.game.misc.room.core.GameContext;
import com.zyd.game.misc.room.core.GameHandler;
import com.zyd.game.misc.room.core.GameView;
import com.zyd.game.misc.room.core.Room;
import com.zyd.game.misc.room.core.RoomType;
import com.zyd.game.misc.room.core.SettlementOutcome;
import com.zyd.game.misc.room.core.StartResult;
import com.zyd.game.misc.room.core.TimerScheduler;
import com.zyd.game.protobuf.support.Message;

/**
 * {@link RoomPushLinks} 的<b>观察者投影</b>：每个座位只收到自己的 {@code gameView}，
 * 离线玩家不推送，解散/结算按在座玩家逐条下发。
 *
 * <h2>为什么这条必须有用例</h2>
 * 「广播一份全量状态」是最自然的写法，也是最严重的事故来源：斗地主的手牌、底牌
 * 一旦进了别人的包，抓包就能看光。这里用<b>不同的视图字节</b>断言每个收件人拿到的
 * 确实是自己的那份，而不是同一份。
 */
public class RoomPushLinksTest {

    /** 记录所有下行帧的假引擎上下文（只实现用到的 {@code sendCmdPbResponse}）。 */
    static final class RecordingServer {
        final List<String> cmds = new ArrayList<>();
        final List<Message> messages = new ArrayList<>();
        final List<Collection<? extends SessionIdentifier>> recipients = new ArrayList<>();

        ServerContext proxy() {
            return (ServerContext) Proxy.newProxyInstance(RoomPushLinksTest.class.getClassLoader(),
                    new Class<?>[] {ServerContext.class}, (proxy, method, args) -> {
                        if ("sendCmdPbResponse".equals(method.getName())) {
                            cmds.add((String) args[0]);
                            messages.add((Message) args[1]);
                            @SuppressWarnings("unchecked")
                            Collection<? extends SessionIdentifier> targets =
                                    (Collection<? extends SessionIdentifier>) args[2];
                            recipients.add(targets);
                            return null;
                        }
                        if ("toString".equals(method.getName())) {
                            return "RecordingServer";
                        }
                        if ("hashCode".equals(method.getName())) {
                            return System.identityHashCode(proxy);
                        }
                        if ("equals".equals(method.getName())) {
                            return proxy == args[0];
                        }
                        throw new UnsupportedOperationException(method.getName());
                    });
        }
    }

    /** 只要实现 SessionIdentifier 的假用户。 */
    static User fakeUser(long userId) {
        return (User) Proxy.newProxyInstance(RoomPushLinksTest.class.getClassLoader(),
                new Class<?>[] {User.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getId" -> userId;
                    case "getIdKey" -> userId;
                    case "getSessionIdKey" -> (int) userId;
                    case "getRegisterTimeNS" -> 0L;
                    case "toString" -> "User[" + userId + "]";
                    case "hashCode" -> Long.hashCode(userId);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
    }

    /** 按座位给出不同视图的游戏：seat=0 是 "0"，seat=1 是 "1"。 */
    static final class PerSeatViewGame implements GameHandler {
        @Override
        public String gameType() {
            return "per-seat";
        }

        @Override
        public StartResult onStart(GameContext ctx) {
            return StartResult.success();
        }

        @Override
        public void onCommand(GameContext ctx, long userId, GameCommand cmd) {
        }

        @Override
        public void onPlayerExit(GameContext ctx, long userId) {
        }

        @Override
        public void onTimeout(GameContext ctx, String kind) {
        }

        @Override
        public GameView viewFor(GameContext ctx, long userId) {
            var seat = ctx.seatOf(userId);
            return new GameView(String.valueOf(seat == null ? -1 : seat.index())
                    .getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public SettlementOutcome settle(GameContext ctx) {
            return new SettlementOutcome(Map.of(0, 3L, 1, -3L), 0, "settled", new byte[0]);
        }
    }

    static final RoomType TYPE = new RoomType("per-seat-2p", "per-seat", 2, 2, 0, Map.of());

    static final TimerScheduler NO_TIMERS = (delayMillis, task) -> () -> {
    };

    /** 房间核心的副作用出口：本用例只关心推送投影，这里全部丢弃。 */
    static final com.zyd.game.misc.room.core.RoomLinks SILENT_LINKS =
            new com.zyd.game.misc.room.core.RoomLinks() {
                @Override
                public void send(long userId, String cmd, Object msg) {
                }

                @Override
                public void broadcast(String cmd, Object msg) {
                }

                @Override
                public void publishState(Room room) {
                }

                @Override
                public void publishSettlement(Room room, SettlementOutcome outcome) {
                }

                @Override
                public void publishDismissed(Room room, String reason) {
                }

                @Override
                public void publishError(long userId, int resultConst, String message) {
                }
            };

    private final RecordingServer server = new RecordingServer();
    private final Map<Long, User> online = new java.util.HashMap<>();

    private Room newRoom() {
        return Room.create("per-seat-2p-1", TYPE, new PerSeatViewGame(),
                SILENT_LINKS, NO_TIMERS, System::currentTimeMillis, new Random(1), 100L);
    }

    private RoomPushLinks links() {
        return new RoomPushLinks(server.proxy(), userId -> online.get(userId));
    }

    @Test
    public void eachSeatGetsOnlyItsOwnProjectedView() {
        Room room = newRoom();
        online.put(100L, fakeUser(100L));
        online.put(101L, fakeUser(101L));
        room.join(101L);

        links().publishState(room);

        assertEquals("两个在座玩家各一条 2_100", 2, server.cmds.size());
        assertTrue(server.cmds.stream().allMatch(RoomPushLinks.CMD_STATE::equals));
        // 收件人各自独立（不是同一条广播）。
        assertEquals(100L, ((User) server.recipients.get(0).iterator().next()).getId());
        assertEquals(101L, ((User) server.recipients.get(1).iterator().next()).getId());
        // 视图按座位不同：0 号看到 "0"，1 号看到 "1"。
        assertEquals("0", gameViewOf(server.messages.get(0)));
        assertEquals("1", gameViewOf(server.messages.get(1)));
    }

    @Test
    public void offlineSeatIsSkippedBecauseReconnectResyncs() {
        Room room = newRoom();
        online.put(100L, fakeUser(100L));
        room.join(101L);

        links().publishState(room);

        assertEquals("离线（无在线用户）的座位不推送，重连走全量同步", 1, server.cmds.size());
        assertEquals(100L, ((User) server.recipients.get(0).iterator().next()).getId());
    }

    @Test
    public void settlementAndDismissalGoToEverySeatedPlayer() {
        Room room = newRoom();
        online.put(100L, fakeUser(100L));
        online.put(101L, fakeUser(101L));
        room.join(101L);

        RoomPushLinks links = links();
        links.publishSettlement(room, new SettlementOutcome(Map.of(0, 5L, 1, -5L), 0, "win", new byte[0]));
        assertEquals(2, server.cmds.size());
        assertTrue(server.cmds.stream().allMatch(RoomPushLinks.CMD_SETTLEMENT::equals));
        Message settlement = server.messages.get(0);
        assertEquals("per-seat-2p-1", settlement.getString("roomId"));
        assertEquals("win", settlement.getString("summary"));
        assertEquals(2, settlement.getList("scoreDeltas").size());

        server.cmds.clear();
        server.messages.clear();
        server.recipients.clear();
        links.publishDismissed(room, "empty");
        assertEquals(2, server.cmds.size());
        assertTrue(server.cmds.stream().allMatch(RoomPushLinks.CMD_DISMISSED::equals));
        assertEquals("empty", server.messages.get(0).getString("reason"));
    }

    @Test
    public void errorGoesToTheTargetUserOnly() {
        online.put(101L, fakeUser(101L));
        links().publishError(101L, 5, "非法阶段");
        links().publishError(999L, 5, "不在线");

        assertEquals(1, server.cmds.size());
        assertEquals(RoomPushLinks.CMD_ERROR, server.cmds.get(0));
        Message error = server.messages.get(0);
        assertEquals(5, error.getInt("resultConst"));
        assertEquals("非法阶段", error.getString("resultMsg"));
    }

    @Test
    public void stateMessageCarriesRoomInfoSeatsAndView() {
        Room room = newRoom();
        online.put(100L, fakeUser(100L));
        room.join(101L);
        // 1 号不在线，但状态消息本身必须包含他在座的信息（只是不推给他）。
        Message msg = RoomPushLinks.stateMessage(room, room.viewFor(100L));
        Message info = msg.getMessage("room");
        assertNotNull(info);
        assertEquals("per-seat-2p-1", info.getString("roomId"));
        assertEquals("per-seat", info.getString("gameType"));
        assertEquals("WAITING", info.getString("phase"));
        assertEquals(2, info.getInt("maxSeats"));
        assertEquals(2, msg.getList("seats").size());
        assertEquals("0", new String((byte[]) msg.getValue("gameView"), StandardCharsets.UTF_8));
    }

    private static String gameViewOf(Message state) {
        return new String((byte[]) state.getValue("gameView"), StandardCharsets.UTF_8);
    }
}
