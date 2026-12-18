package com.zyd.game.gameserver.module.room;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.SessionRequestExecutor;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.gameserver.module.room.runtime.CountingGameHandler;
import com.zyd.game.gameserver.module.room.runtime.RoomHost;
import com.zyd.game.gameserver.module.room.runtime.RoomManager;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.misc.room.core.Room;
import com.zyd.game.misc.room.core.RoomPhase;
import com.zyd.game.misc.room.core.RoomResultConst;
import com.zyd.game.misc.room.core.RoomType;
import com.zyd.game.misc.room.core.SettlementOutcome;
import com.zyd.game.misc.room.core.TimerScheduler;
import com.zyd.game.protobuf.support.Message;

/**
 * <b>房间全链路</b>：从 {@code 2_0} 建房到 {@code 2_102} 解散，全部经由真实的
 * {@link RoomCommandListeners} → {@link RoomManager} → {@link Room} → {@link RoomPushLinks}。
 *
 * <h2>为什么这条必须有用例</h2>
 * 单测各自绿不代表拼起来能跑：监听器回包在会话 lane 上、房间改动在 actor 上、
 * 推送在房间上下文里，三处串行点的接缝只有整条链路能验证。它同时锁住两件容易退化的事：
 * <ul>
 *   <li><b>逐座位投影</b>：每个玩家收到的 {@code 2_100} 里 {@code gameView} 是自己的；</li>
 *   <li><b>回包顺序与场景</b>：错误（{@code 2_200}）与请求回包分别落在什么阶段。</li>
 * </ul>
 *
 * <h2>为什么不启真引擎</h2>
 * 真引擎要库与 Redis。这里用：同步执行器代替会话 lane 与房间 actor（都是「串行」语义，
 * 同步执行就是最严格的串行），假 {@link ServerContext} 只记录下行帧，假 {@link Session}
 * 只提供登录态与 {@code User}。这验证的是<b>链路接线</b>，运行时的线程与邮箱由
 * {@code RoomActorRuntime} / {@code SessionRequestLane} 自己的用例覆盖。
 */
public class RoomLifecycleIntegrationTest {

    // ------------------------------------------------------------------ 假基础设施

    /** 一帧下行。 */
    record Frame(String cmd, Message message, List<? extends SessionIdentifier> targets) {
        long recipientId() {
            assertEquals("本用例的下行都是单播", 1, targets.size());
            return ((User) targets.iterator().next()).getId();
        }
    }

    /** 记录下行帧、同步执行会话任务的假引擎上下文。 */
    static final class RecordingServer {
        final List<Frame> frames = new ArrayList<>();
        final SessionRequestExecutor syncExecutor = (sessionIdKey, task) -> task.run();

        ServerContext proxy() {
            return (ServerContext) Proxy.newProxyInstance(
                    RoomLifecycleIntegrationTest.class.getClassLoader(),
                    new Class<?>[] {ServerContext.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "sendCmdPbResponse" -> {
                            @SuppressWarnings("unchecked")
                            Collection<? extends SessionIdentifier> targets =
                                    (Collection<? extends SessionIdentifier>) args[2];
                            frames.add(new Frame((String) args[0], (Message) args[1], List.copyOf(targets)));
                            yield null;
                        }
                        case "sessionRequestExecutor" -> syncExecutor;
                        case "eventBuses" -> List.of();
                        case "toString" -> "RecordingServer";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
        }

        List<Frame> of(String cmd) {
            return frames.stream().filter(f -> f.cmd().equals(cmd)).toList();
        }

        /** 某玩家收到的最后一条状态帧。 */
        Message lastStateFor(long userId) {
            return of(RoomPushLinks.CMD_STATE).stream()
                    .filter(f -> f.recipientId() == userId)
                    .reduce((a, b) -> b)
                    .orElseThrow(() -> new AssertionError("没有发给 " + userId + " 的状态帧"))
                    .message();
        }

        void clear() {
            frames.clear();
        }
    }

    /** 假用户：只实现下行寻址与断言用到的能力。 */
    static User fakeUser(long userId) {
        return (User) Proxy.newProxyInstance(RoomLifecycleIntegrationTest.class.getClassLoader(),
                new Class<?>[] {User.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getId" -> userId;
                    case "getIdKey" -> userId;
                    case "getSessionIdKey" -> (int) userId;
                    case "getRegisterTimeNS" -> 0L;
                    case "identifierEquals" -> proxy == args[0];
                    case "toString" -> "User[" + userId + "]";
                    case "hashCode" -> Long.hashCode(userId);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    /** 假会话：已验证、绑定了一个用户；其余能力用安全默认值。 */
    static Session fakeSession(long userId, User user) {
        return (Session) Proxy.newProxyInstance(RoomLifecycleIntegrationTest.class.getClassLoader(),
                new Class<?>[] {Session.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "isValidated" -> true;
                    case "isClosed", "isWillClose" -> false;
                    case "getPropValue" -> args[0] == User.class ? user : null;
                    case "getSessionIdKey" -> (int) userId;
                    case "nextRqstSeq", "nextRspnSeq" -> 0;
                    case "toString" -> "Session[" + userId + "]";
                    case "hashCode" -> Long.hashCode(userId);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    /** 手动触发的一次性计时器。 */
    static final class ManualTimers implements TimerScheduler {
        final List<Runnable> pending = new ArrayList<>();

        @Override
        public TimerHandle scheduleOnce(long delayMillis, Runnable task) {
            pending.add(task);
            return () -> pending.remove(task);
        }

        void fireAll() {
            List<Runnable> snapshot = new ArrayList<>(pending);
            pending.clear();
            snapshot.forEach(Runnable::run);
        }
    }

    // ------------------------------------------------------------------ 装配

    private final RecordingServer server = new RecordingServer();
    private final Map<Long, User> online = new HashMap<>();
    private final Map<Long, Session> sessions = new HashMap<>();
    private final Map<String, ManualTimers> timersByRoom = new HashMap<>();
    private final List<SettlementOutcome> settlements = new ArrayList<>();

    private RoomManager manager;
    private RoomCommandListeners listeners;

    @Before
    public void setUp() {
        manager = new RoomManager((roomId, task) -> task.run(),
                (roomId, type) -> new RoomPushLinks(server.proxy(), online::get),
                (roomId, round, type, outcome) -> settlements.add(outcome),
                roomId -> timersByRoom.computeIfAbsent(roomId, id -> new ManualTimers()), System::currentTimeMillis, new Random(3));
        RoomType type = RoomHost.debugRoomType();
        manager.registerRoomType(type);
        manager.registerGameHandler(new CountingGameHandler());
        RoomRuntime.install(manager);
        listeners = new RoomCommandListeners(server.proxy());
    }

    @After
    public void tearDown() {
        RoomRuntime.uninstall();
    }

    private Session player(long userId) {
        User user = fakeUser(userId);
        online.put(userId, user);
        Session session = fakeSession(userId, user);
        sessions.put(userId, session);
        return session;
    }

    private static Message request(String... keyValues) {
        Message msg = Message.create();
        for (int i = 0; i < keyValues.length; i += 2) {
            msg.putString(keyValues[i], keyValues[i + 1]);
        }
        return msg;
    }

    private String createRoom(long owner) {
        server.clear();
        listeners.handleCreate(RoomPushLinks.CMD_CREATE, request("roomType", "room-debug"), player(owner));
        Frame frame = server.of(RoomPushLinks.CMD_CREATE).get(0);
        assertEquals(0, frame.message().getInt("resultConst"));
        assertEquals(0, frame.message().getInt("seat"));
        String roomId = frame.message().getString("roomId");
        assertNotNull(roomId);
        return roomId;
    }

    // ------------------------------------------------------------------ 用例

    @Test
    public void fullLifecycleFromCreateToDismiss() {
        final long alice = 100L;
        final long bob = 101L;

        String roomId = createRoom(alice);
        assertEquals(roomId, manager.roomIdOf(alice));

        // 2_1 加入：回包成功，且两端都收到全量状态。
        listeners.handleJoin(RoomPushLinks.CMD_JOIN, request("roomId", roomId), player(bob));
        assertEquals(0, server.of(RoomPushLinks.CMD_JOIN).get(0).message().getInt("resultConst"));
        assertEquals(roomId, manager.roomIdOf(bob));
        assertEquals(2, server.of(RoomPushLinks.CMD_STATE).size());

        // 2_3 准备：第二个人准备后自动开局。
        server.clear();
        listeners.handleReady(RoomPushLinks.CMD_READY, request("roomId", roomId), sessions.get(alice));
        listeners.handleReady(RoomPushLinks.CMD_READY, request("roomId", roomId), sessions.get(bob));
        Room room = manager.room(roomId);
        assertEquals(RoomPhase.PLAYING, room.phase());
        assertEquals(1, room.round());
        assertEquals(2, server.of(RoomPushLinks.CMD_READY).size());
        // 逐座位投影：各自看到自己的座位号。
        assertEquals("seat=0 round=1", gameViewOf(server.lastStateFor(alice)));
        assertEquals("seat=1 round=1", gameViewOf(server.lastStateFor(bob)));

        // 对局中再准备：被房间拒绝（2_200），回包也是 ILLEGAL_PHASE。
        server.clear();
        listeners.handleReady(RoomPushLinks.CMD_READY, request("roomId", roomId), sessions.get(alice));
        assertEquals(RoomResultConst.ILLEGAL_PHASE,
                server.of(RoomPushLinks.CMD_READY).get(0).message().getInt("resultConst"));
        assertEquals(RoomResultConst.ILLEGAL_PHASE,
                server.of(RoomPushLinks.CMD_ERROR).get(0).message().getInt("resultConst"));

        // 对局中第三人加入：GAME_IN_PROGRESS，且不占座。
        server.clear();
        listeners.handleJoin(RoomPushLinks.CMD_JOIN, request("roomId", roomId), player(102L));
        assertEquals(RoomResultConst.GAME_IN_PROGRESS,
                server.of(RoomPushLinks.CMD_JOIN).get(0).message().getInt("resultConst"));
        assertNull(manager.roomIdOf(102L));

        // 2_2 局中离开：交给插件（计数游戏直接结束本局）→ 结算落端口 + 2_101 下发。
        server.clear();
        listeners.handleLeave(RoomPushLinks.CMD_LEAVE, request("roomId", roomId), sessions.get(bob));
        assertEquals(RoomPhase.SETTLEMENT, room.phase());
        assertEquals(1, settlements.size());
        assertEquals("counting", settlements.get(0).summary());
        assertEquals(2, server.of(RoomPushLinks.CMD_SETTLEMENT).size());
        assertEquals(2, server.of(RoomPushLinks.CMD_STATE).size());

        // 2_4 两人都投票 → 第二局开局。
        server.clear();
        listeners.handleNextRound(RoomPushLinks.CMD_NEXT_ROUND, request("roomId", roomId), sessions.get(alice));
        assertEquals("还没有全员投票，不能开局", RoomPhase.SETTLEMENT, room.phase());
        listeners.handleNextRound(RoomPushLinks.CMD_NEXT_ROUND, request("roomId", roomId), sessions.get(bob));
        assertEquals(RoomPhase.PLAYING, room.phase());
        assertEquals(2, room.round());
        assertEquals("seat=0 round=2", gameViewOf(server.lastStateFor(alice)));
        assertEquals("seat=1 round=2", gameViewOf(server.lastStateFor(bob)));

        // 第 2 局：alice 局中离开 → 再次结算；bob 在结算阶段离开 → 释放座位。
        listeners.handleLeave(RoomPushLinks.CMD_LEAVE, request("roomId", roomId), sessions.get(alice));
        assertEquals(RoomPhase.SETTLEMENT, room.phase());
        assertEquals(2, settlements.size());
        listeners.handleLeave(RoomPushLinks.CMD_LEAVE, request("roomId", roomId), sessions.get(bob));
        assertNull(manager.roomIdOf(bob));
        assertEquals(1, room.seatedCount());

        // 关服：房间解散，仍坐在房间里的 alice 收到 2_102。
        server.clear();
        RoomRuntime.uninstall();
        Frame dismissed = server.of(RoomPushLinks.CMD_DISMISSED).get(0);
        assertEquals(alice, dismissed.recipientId());
        assertEquals("managerClose", dismissed.message().getString("reason"));
        assertEquals(roomId, dismissed.message().getString("roomId"));
        assertTrue(room.isDestroyed());
        assertEquals(0, manager.roomCount());
        assertNull(manager.roomIdOf(alice));
    }

    @Test
    public void unknownRoomTypeIsRejectedWithoutLeakingConfig() {
        server.clear();
        listeners.handleCreate(RoomPushLinks.CMD_CREATE, request("roomType", "no-such-type"), player(200L));
        Message response = server.of(RoomPushLinks.CMD_CREATE).get(0).message();
        assertEquals(RoomResultConst.GAME_REJECTED, response.getInt("resultConst"));
        assertFalse("不能把服务端已注册的类型列表带出去",
                response.getString("resultMsg").contains("room-debug"));
        assertEquals(0, manager.roomCount());
    }

    @Test
    public void missingRuntimeRepliesRoomBusyInsteadOfSilence() {
        RoomRuntime.uninstall();
        server.clear();
        listeners.handleCreate(RoomPushLinks.CMD_CREATE, request("roomType", "room-debug"), player(300L));
        Message response = server.of(RoomPushLinks.CMD_CREATE).get(0).message();
        assertEquals("运行时未就绪必须回可解释的错误码，而不是让客户端等超时",
                RoomResultConst.ROOM_BUSY, response.getInt("resultConst"));
    }

    private static String gameViewOf(Message state) {
        return new String((byte[]) state.getValue("gameView"), StandardCharsets.UTF_8);
    }
}
