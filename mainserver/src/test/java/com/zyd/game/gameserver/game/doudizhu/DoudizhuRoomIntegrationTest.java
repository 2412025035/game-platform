package com.zyd.game.gameserver.game.doudizhu;

import com.zyd.game.gameserver.module.doudizhu.DoudizhuCommands;
import com.zyd.game.gameserver.module.doudizhu.DoudizhuPlugin;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.gameserver.module.room.RoomCommandListeners;
import com.zyd.game.gameserver.module.room.RoomPushLinks;
import com.zyd.game.gameserver.module.room.RoomRuntime;
import com.zyd.game.gameserver.module.room.RoomTestLinks;
import com.zyd.game.misc.room.runtime.DirectRoomExecutor;
import com.zyd.game.misc.room.runtime.RoomManager;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.misc.room.core.Room;
import com.zyd.game.misc.room.core.RoomPhase;
import com.zyd.game.misc.room.plugin.GamePlugin;
import com.zyd.game.misc.room.plugin.GamePlugins;
import com.zyd.game.misc.room.core.SettlementFact;
import com.zyd.game.misc.room.core.TimerScheduler;
import com.zyd.game.protobuf.support.Message;
import com.zyd.game.protobuf.support.ProtobufDescriptorPool;
import com.zyd.game.protobuf.support.ProtobufMappingPool;
import com.zyd.game.protobuf.support.ProtobufMessage;

/**
 * <b>斗地主全链路</b>：{@code 2_0} 建房 → 两人加入 → 全员准备 → 自动开局 → 叫分 → 出牌 → 结算，
 * 全部经由真实的 {@link DoudizhuListeners} / {@link RoomCommandListeners} → {@link RoomManager}
 * → {@code Room} → {@link DoudizhuHandler}。
 *
 * <h2>它锁住什么</h2>
 * <ul>
 *   <li><b>私有信息不外泄</b>：{@code 3_100} 是逐座位下发的，别人的手牌只有张数；</li>
 *   <li><b>协议字段名</b>：插件按名字读写消息，描述符一漂移就在这里 {@code Key NOT Exist}；</li>
 *   <li><b>一整局能打完</b>：叫分、地主拿底牌、出牌推进、超时托管、结算落端口，不会卡在半路。</li>
 * </ul>
 *
 * <h2>为什么断言读推送帧而不是 {@code 2_100}</h2>
 * 房间只在座位 / 阶段变化时 {@code publishState}；对局中的换人和出牌走插件自己的
 * {@code 3_101} / {@code 3_102}，{@code 2_100} 会停留在开局那一刻的快照。读最新的推送帧
 * 才是读「玩家此刻真正看到的东西」。
 *
 * <h2>为什么不启真引擎</h2>
 * 与 {@code RoomLifecycleIntegrationTest} 同一理由：同步执行器代替会话 lane 与房间 actor
 * （同步执行就是最严格的串行），假 {@link ServerContext} 记录下行帧，手动计时器控制超时。
 */
public class DoudizhuRoomIntegrationTest {

    private static final long ALICE = 100L;
    private static final long BOB = 101L;
    private static final long CAROL = 102L;
    private static final List<Long> PLAYERS = List.of(ALICE, BOB, CAROL);

    // ------------------------------------------------------------------ 假基础设施

    /** 一帧下行（收件人是会话标识：回包发给会话，推送发给用户，两者都实现它）。 */
    record Frame(String cmd, Message message, List<? extends SessionIdentifier> targets) {
        int recipientKey() {
            assertEquals("本用例的下行都是单播", 1, targets.size());
            return targets.get(0).getSessionIdKey();
        }
    }

    /** 记录下行帧的假引擎上下文。 */
    static final class RecordingServer {
        final List<Frame> frames = new ArrayList<>();

        ServerContext proxy() {
            return (ServerContext) java.lang.reflect.Proxy.newProxyInstance(
                    DoudizhuRoomIntegrationTest.class.getClassLoader(),
                    new Class<?>[] {ServerContext.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "sendCmdPbResponse" -> {
                            @SuppressWarnings("unchecked")
                            java.util.Collection<? extends SessionIdentifier> targets =
                                    (java.util.Collection<? extends SessionIdentifier>) args[2];
                            frames.add(new Frame((String) args[0], (Message) args[1], List.copyOf(targets)));
                            yield null;
                        }
                        case "sessionRequestExecutor" -> (com.zyd.game.engine.api.SessionRequestExecutor)
                                (sessionIdKey, task) -> task.run();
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

        List<Frame> ofFor(String cmd, long userId) {
            return of(cmd).stream().filter(f -> f.recipientKey() == userId).toList();
        }

        Frame last(String cmd) {
            return of(cmd).stream().reduce((a, b) -> b)
                    .orElseThrow(() -> new AssertionError("没有收到过 " + cmd));
        }

        Frame lastFor(String cmd, long userId) {
            return ofFor(cmd, userId).stream().reduce((a, b) -> b)
                    .orElseThrow(() -> new AssertionError("没有发给 " + userId + " 的 " + cmd));
        }

        void clear() {
            frames.clear();
        }
    }

    static User fakeUser(long userId) {
        return (User) java.lang.reflect.Proxy.newProxyInstance(DoudizhuRoomIntegrationTest.class.getClassLoader(),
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

    static Session fakeSession(long userId, User user) {
        return (Session) java.lang.reflect.Proxy.newProxyInstance(DoudizhuRoomIntegrationTest.class.getClassLoader(),
                new Class<?>[] {Session.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "isValidated" -> true;
                    case "isClosed", "isWillClose" -> false;
                    case "getPropValue" -> args[0] == User.class ? user : null;
                    case "getSessionIdKey" -> (int) userId;
                    case "getRegisterTimeNS" -> 0L;
                    case "nextRqstSeq", "nextRspnSeq" -> 0;
                    case "identifierEquals" -> proxy == args[0];
                    case "toString" -> "Session[" + userId + "]";
                    case "hashCode" -> Long.hashCode(userId);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    /** 手动触发的一次性计时器：只触发最近排的那个（旧的多半已被 cancel）。 */
    static final class ManualTimers implements TimerScheduler {
        final List<Runnable> pending = new ArrayList<>();

        @Override
        public TimerHandle scheduleOnce(long delayMillis, Runnable task) {
            pending.add(task);
            return () -> pending.remove(task);
        }

        void fireLatest() {
            if (!pending.isEmpty()) {
                pending.remove(pending.size() - 1).run();
            }
        }
    }

    // ------------------------------------------------------------------ 装配

    private final RecordingServer server = new RecordingServer();
    private final Map<Long, User> online = new HashMap<>();
    private final Map<Long, Session> sessions = new HashMap<>();
    private final Map<String, ManualTimers> timersByRoom = new HashMap<>();
    private final List<SettlementFact> settlements = new ArrayList<>();

    private RoomManager manager;
    private RoomCommandListeners roomListeners;
    private DoudizhuListeners ddzListeners;
    private String roomId;

    @Before
    public void setUp() {
        ProtobufMappingPool.instance.loadFiles(protoRoot().resolve("mapping").resolve("doudizhu.xml").toString());
        ProtobufDescriptorPool.instance.loadFiles(protoRoot().resolve("ds").resolve("doudizhu.ds").toString());
        manager = new RoomManager(DirectRoomExecutor.INSTANCE,
                (roomId, type) -> RoomTestLinks.of(server.proxy(), online::get),
                fact -> settlements.add(fact),
                roomId -> timersByRoom.computeIfAbsent(roomId, id -> new ManualTimers()),
                System::currentTimeMillis, new Random(5));
        GamePlugins.registerAll(manager);
        RoomRuntime.install(manager);
        roomListeners = new RoomCommandListeners(server.proxy());
        ddzListeners = new DoudizhuListeners(server.proxy());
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

    private static Message request(String key, String value) {
        return Message.create().putString(key, value);
    }

    /** 建房（房主）→ 两人加入 → 三人准备，返回已开局的房间。 */
    private Room startThreePlayerRoom() {
        server.clear();
        roomListeners.handleCreate(RoomPushLinks.CMD_CREATE, request("roomType", DoudizhuPlugin.ROOM_TYPE_ID),
                player(ALICE));
        roomId = server.of(RoomPushLinks.CMD_CREATE).get(0).message().getString("roomId");
        assertNotNull(roomId);

        roomListeners.handleJoin(RoomPushLinks.CMD_JOIN, request("roomId", roomId), player(BOB));
        roomListeners.handleJoin(RoomPushLinks.CMD_JOIN, request("roomId", roomId), player(CAROL));
        Room room = manager.room(roomId);
        // 满员且全员准备才开局；第三个人准备后房间立刻进入 PLAYING，所以循环里要判阶段。
        for (long userId : PLAYERS) {
            if (room.phase() != RoomPhase.WAITING) {
                break;
            }
            roomListeners.handleReady(RoomPushLinks.CMD_READY, request("roomId", roomId), sessions.get(userId));
        }
        assertEquals(RoomPhase.PLAYING, room.phase());
        return room;
    }

    /** 当前该行动的座位（叫分或出牌，取最新一条 {@code 3_101}）。 */
    private int turnSeat() {
        return server.last("3_101").message().getInt("seat");
    }

    private long turnUser() {
        return PLAYERS.get(turnSeat());
    }

    /** 让当前回合的玩家叫 3 分（立刻定地主）。 */
    private void bidThree() {
        long userId = turnUser();
        ddzListeners.handleBid("3_0", bidRequest(roomId, 3), sessions.get(userId));
    }

    // ------------------------------------------------------------------ 用例

    /** 三人准备后自动开局：每人各收到自己的 17 张手牌，且不包含别人的牌。 */
    @Test
    public void gameStartsAndDealsPrivateHandsToEachSeat() {
        startThreePlayerRoom();
        List<Integer> all = new ArrayList<>();
        for (long userId : PLAYERS) {
            Message deal = server.lastFor("3_100", userId).message();
            List<Integer> hand = deal.getList("hand");
            assertEquals("开局每人 17 张", 17, hand.size());
            assertEquals("叫分中不该有底牌", 0, deal.getList("bottom").size());
            all.addAll(hand);
        }
        assertEquals("三人的手牌互不重叠（共 51 张）", 51, all.stream().distinct().count());
    }

    /** 叫分：地主拿底牌（20 张），另外两家仍是 17 张，且只有地主看到底牌。 */
    @Test
    public void landlordGetsBottomCardsAfterBidding() {
        startThreePlayerRoom();
        int landlordSeat = turnSeat();
        long landlord = PLAYERS.get(landlordSeat);

        bidThree();

        for (long userId : PLAYERS) {
            Message deal = server.lastFor("3_100", userId).message();
            assertEquals(landlordSeat, deal.getInt("landlordSeat"));
            if (userId == landlord) {
                assertEquals("地主 20 张", 20, deal.getList("hand").size());
                assertEquals("地主看得到底牌", 3, deal.getList("bottom").size());
            } else {
                assertEquals("农民 17 张", 17, deal.getList("hand").size());
                assertEquals("农民看不到底牌", 0, deal.getList("bottom").size());
            }
        }
    }

    /** 非本人回合的命令被拒，且只回给本人（3_200 单播），不推进轮次。 */
    @Test
    public void outOfTurnCommandIsRejectedPrivately() {
        startThreePlayerRoom();
        int firstSeat = turnSeat();
        long notTurn = PLAYERS.get((firstSeat + 1) % 3);

        server.clear();
        ddzListeners.handleBid("3_0", bidRequest(roomId, 1), sessions.get(notTurn));

        assertEquals(1, server.ofFor("3_200", notTurn).size());
        assertTrue("错误只发给本人", server.of("3_200").stream().allMatch(f -> f.recipientKey() == notTurn));
        assertTrue("被拒的请求不能推进轮次", server.of("3_101").isEmpty());
    }

    /** 一整局能打完：叫 3 分定地主后，靠超时托管一路打到结算。 */
    @Test
    public void fullGameReachesSettlement() {
        Room room = startThreePlayerRoom();
        bidThree();

        ManualTimers timers = timersByRoom.get(roomId);
        int guard = 0;
        while (room.phase() == RoomPhase.PLAYING) {
            assertTrue("对局未终止（可能轮次卡死）", guard++ < 400);
            timers.fireLatest();
        }

        assertEquals(RoomPhase.SETTLEMENT, room.phase());
        assertEquals(1, settlements.size());
        SettlementFact fact = settlements.get(0);
        assertEquals("三人各有一份分数变化", 3, fact.participants().size());
        assertEquals("净和为零", 0L,
                fact.participants().stream().mapToLong(SettlementFact.Participant::scoreDelta).sum());
        assertTrue("胜者座位必须落在 0..2", fact.winnerSeat() >= 0 && fact.winnerSeat() < 3);
        // 座位号在房间侧就映射成了玩家 id：游戏服不需要认识座位表。
        assertEquals("参与者必须是真实玩家 id", 3,
                fact.participants().stream().map(SettlementFact.Participant::userId).distinct().count());
    }

    /**
     * 插件主动推给玩家的每个 {@code 3_*} 命令字都必须在 {@link GamePlugin#pushCommands()} 里声明。
     *
     * <p>跨服房间经通道 C 推这些帧时，入站操作名是 {@code room.game:<cmd>}；漏声明就让整条
     * 推送静默丢失（互调层只有一条 UNSUPPORTED），本地对局却完全正常 —— 只有这里盯得住。
     */
    @Test
    public void allPluginPushedCommandsAreDeclaredForCrossServerForwarding() {
        Room room = startThreePlayerRoom();
        bidThree();
        // 触发 3_200（单播错误）与 3_3（提示推送）。
        int seat = turnSeat();
        long notTurn = PLAYERS.get((seat + 1) % 3);
        ddzListeners.handleBid("3_0", bidRequest(roomId, 1), sessions.get(notTurn));
        ddzListeners.handleHint("3_3", request("roomId", roomId), sessions.get(turnUser()));
        ManualTimers timers = timersByRoom.get(roomId);
        int guard = 0;
        while (room.phase() == RoomPhase.PLAYING) {
            assertTrue("对局未终止（可能轮次卡死）", guard++ < 400);
            timers.fireLatest();
        }

        // 推送发给玩家（User），回执发给会话（Session）：只取前者才算插件主动推送。
        Set<String> pushed = new HashSet<>();
        for (Frame frame : server.frames) {
            if (frame.cmd().startsWith("3_") && frame.targets().get(0) instanceof User) {
                pushed.add(frame.cmd());
            }
        }
        assertEquals("本用例应覆盖到全部推送命令字", Set.of("3_3", "3_100", "3_101", "3_102", "3_200"), pushed);
        assertTrue("插件推送的命令字必须在 pushCommands 声明：" + pushed,
                new DoudizhuPlugin().pushCommands().containsAll(pushed));
    }

    /** 提示：轮到出牌时回一手（可能为空）合法牌，且不推进轮次。 */
    @Test
    public void hintReturnsCardsWithoutChangingTurn() {
        startThreePlayerRoom();
        bidThree();
        long landlord = turnUser();
        // 手牌在清空帧之前取（3_100 是逐座位下发的，含各自的完整手牌）。
        Set<Integer> hand = new HashSet<>(server.lastFor("3_100", landlord).message().getList("hand"));

        server.clear();
        ddzListeners.handleHint("3_3", request("roomId", roomId), sessions.get(landlord));

        // 同一个命令号有两帧：插件的提示内容 + 监听器的回执；取带 cards 的那帧。
        List<Frame> hints = server.ofFor("3_3", landlord).stream()
                .filter(f -> f.message().hasValueActually("cards")).toList();
        assertEquals(1, hints.size());
        Message hint = hints.get(0).message();
        assertEquals("回执成功", 0, hint.getInt("resultConst"));
        assertTrue("提示的牌必须在自己手里", hand.containsAll(hint.getList("cards")));
        assertTrue("提示不换人", server.of("3_101").isEmpty());
    }

    /** 叫分超时 = 不叫：计时器触发后轮次前进到下一家。 */
    @Test
    public void bidTimeoutCountsAsPass() {
        startThreePlayerRoom();
        int firstSeat = turnSeat();
        timersByRoom.get(roomId).fireLatest();
        assertEquals("超时后轮到下一家", (firstSeat + 1) % 3, turnSeat());
    }

    // ------------------------------------------------------------------ 小工具

    private static Message bidRequest(String roomId, int score) {
        return ProtobufMessage.create(DoudizhuCommands.class.getPackageName() + ".BidReq")
                .putString("roomId", roomId)
                .putInt("score", score);
    }

    /** 与 {@code RoomProtoContractTest} 一致：从模块目录向上找仓库根的 {@code proto} 树。 */
    private static java.nio.file.Path protoRoot() {
        java.nio.file.Path dir = java.nio.file.Path.of(System.getProperty("user.dir")).toAbsolutePath();
        java.nio.file.Path relative = java.nio.file.Path.of("proto", "com", "zyd", "game", "gameserver",
                "module", "doudizhu");
        java.nio.file.Path underPlatform = java.nio.file.Path.of("game-platform").resolve(relative);
        for (int depth = 0; depth < 5 && dir != null; depth++) {
            for (java.nio.file.Path candidate : List.of(dir.resolve(relative), dir.resolve(underPlatform))) {
                if (java.nio.file.Files.isRegularFile(candidate.resolve("doudizhu.proto"))) {
                    return candidate;
                }
            }
            dir = dir.getParent();
        }
        throw new AssertionError("找不到 doudizhu 协议目录（从 user.dir 向上找 proto/...）");
    }
}
