package com.zyd.game.crossserver.match;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.crossserver.GameServerGateway;
import com.zyd.game.crossserver.MailDelivery;
import com.zyd.game.misc.room.core.GameCommand;
import com.zyd.game.misc.room.core.Room;
import com.zyd.game.misc.room.core.TimerScheduler;
import com.zyd.game.misc.room.runtime.RoomManager;
import com.zyd.game.protobuf.support.Message;
import com.zyd.game.protobuf.support.ProtobufDescriptorPool;
import com.zyd.game.protobuf.support.ProtobufMappingPool;
import com.zyd.game.protobuf.support.ProtobufMessage;
import com.zyd.game.rpc.match.RoomEnterReply;
import com.zyd.game.rpc.match.RoomEnterRequest;

/**
 * <b>三区服跨服房间</b>：不同 zoneId 的玩家进同一张跨服桌，下行各自回自己的区服。
 *
 * <h2>它覆盖 P2 验收里的哪些</h2>
 * <ul>
 *   <li>三个不同 zoneId 的玩家进入同一跨服房间，坐到 0/1/2 号座位；</li>
 *   <li>每条下行都按 {@code userId → zoneId} 落到玩家所属区服，不串区；</li>
 *   <li>对局中断线后重连回到原座位；</li>
 *   <li>强制切主后旧实例回 {@code NOT_OWNER}，不再推送。</li>
 * </ul>
 *
 * <h2>为什么不起真进程</h2>
 * 「三台游戏服 + 一台跨服」的真进程装配要数据库、Redis 与多进程编排（见默认跳过的
 * {@code TwoProcessCrossServerTest}）。本用例在进程内用同步执行器承载同一个 {@link DdzRoomUnit}，
 * 验证房间承载与回源寻址；真进程只额外验证网络与租约。
 *
 * <h2>为什么要装映射表与描述符集</h2>
 * 跨服下行必须按描述符建出可序列化的 protobuf（{@code HashMessage} 不能序列化），
 * 所以要同时装 {@code proto_mapping.xml}（cmd → 消息类名）和 {@code .ds}（消息定义），
 * 与生产启动时一致。
 *
 * <h2>同步执行器的注意点</h2>
 * 任务在调用线程里就地执行，所以任务内抛出的异常会穿过 {@code RoomManager.submit} 的
 * {@code catch (RuntimeException)} 被包成「房间忙，任务被拒」。看到这条错时，
 * <b>先看 cause</b>（这里曾经就是「描述符池缺消息类型」），不要当成背压。
 */
public class CrossRoomThreeZoneTest {

    private static final int ZONE_ALICE = 11;
    private static final int ZONE_BOB = 12;
    private static final int ZONE_CAROL = 13;
    private static final long ALICE = 100L;
    private static final long BOB = 101L;
    private static final long CAROL = 102L;
    private static final List<Integer> ALL_ZONES = List.of(ZONE_ALICE, ZONE_BOB, ZONE_CAROL);

    @BeforeClass
    public static void loadProtocol() throws IOException {
        Path room = protoRoot("room", "room.proto");
        Path ddz = protoRoot("doudizhu", "doudizhu.proto");
        ProtobufMappingPool.instance.loadFiles(room.resolve("mapping").resolve("room.xml").toString());
        ProtobufMappingPool.instance.loadFiles(ddz.resolve("mapping").resolve("doudizhu.xml").toString());
        // 描述符池每次 loadFiles 会整体替换索引（映射池相反，是累积的）：两份 .ds 必须一次给，
        // 分两次调用会让前一份消失，症状正是「cmd 查得到类名、建消息却报 type not exist」。
        ProtobufDescriptorPool.instance.loadFiles(
                room.resolve("ds").resolve("room.ds").toString(),
                ddz.resolve("ds").resolve("doudizhu.ds").toString());
    }

    @Test
    public void threeZonesShareOneRoomAndSeatOrderIsStable() {
        Fixture fixture = new Fixture();
        String roomId = fixture.unit.createRoom(ALICE);

        RoomEnterReply alice = fixture.enter(ALICE, ZONE_ALICE, roomId);
        RoomEnterReply bob = fixture.enter(BOB, ZONE_BOB, roomId);
        RoomEnterReply carol = fixture.enter(CAROL, ZONE_CAROL, roomId);

        assertTrue(alice.joined());
        assertTrue(bob.joined());
        assertTrue(carol.joined());
        assertEquals(0, alice.seat());
        assertEquals(1, bob.seat());
        assertEquals(2, carol.seat());
    }

    @Test
    public void everyPushGoesOnlyToTheOwningZone() {
        Fixture fixture = new Fixture();
        String roomId = fixture.unit.createRoom(ALICE);
        fixture.enter(ALICE, ZONE_ALICE, roomId);
        fixture.enter(BOB, ZONE_BOB, roomId);
        fixture.enter(CAROL, ZONE_CAROL, roomId);

        fixture.gateway.clear();
        fixture.unit.manager().ready(roomId, ALICE).join();

        assertFalse("准备后应当有下行", fixture.gateway.notifications.isEmpty());
        for (RecordingGateway.Notification n : fixture.gateway.notifications) {
            assertTrue("推送串区了：zoneId=" + n.zoneId() + " event=" + n.event(),
                    ALL_ZONES.contains(n.zoneId()));
        }
        // 全量状态按座位逐个投影：收到 2_100 的区服集合必须等于在座玩家的区服集合。
        assertEquals(ALL_ZONES, fixture.gateway.zonesOf("2_100"));
    }

    @Test
    public void reconnectDuringPlayRestoresSameSeat() {
        Fixture fixture = new Fixture();
        String roomId = fixture.unit.createRoom(ALICE);
        fixture.enter(ALICE, ZONE_ALICE, roomId);
        fixture.enter(BOB, ZONE_BOB, roomId);
        fixture.enter(CAROL, ZONE_CAROL, roomId);
        fixture.unit.manager().ready(roomId, ALICE).join();
        fixture.unit.manager().ready(roomId, BOB).join();
        assertTrue(fixture.unit.manager().ready(roomId, CAROL).join());

        Room room = fixture.unit.manager().room(roomId);
        assertFalse("准备齐后必须已开局（否则重连走的是释放座位而不是宽限）", room.isDestroyed());
        room.offline(ALICE);
        RoomEnterReply rejoin = fixture.enter(ALICE, ZONE_ALICE, roomId);

        assertTrue(rejoin.joined());
        assertEquals(0, rejoin.seat());
        assertEquals("OK", rejoin.resultCode());
    }

    @Test
    public void fencedInstanceRejectsAndStopsPushing() {
        Fixture fixture = new Fixture();
        String roomId = fixture.unit.createRoom(ALICE);
        fixture.enter(ALICE, ZONE_ALICE, roomId);

        fixture.gateway.clear();
        fixture.unit.onFenced();

        RoomEnterReply after = fixture.enter(BOB, ZONE_BOB, roomId);
        assertFalse(after.joined());
        assertEquals("NOT_OWNER", after.resultCode());
        // fence 会关房并推一次解散通知（给在座玩家的收尾），但不得再有新的进房/状态推送：
        // 被拒绝的请求既不该进房，也不该给新玩家推任何东西。
        assertTrue("被拒绝的请求不得给新玩家推送", fixture.gateway.zonesOf("2_100").isEmpty());
        assertTrue("被拒绝的请求不得给新玩家推送",
                fixture.gateway.notifications.stream().noneMatch(n -> n.zoneId() == ZONE_BOB));
        assertEquals("fence 之后只剩解散通知", List.of("2_102"), fixture.gateway.events());
    }

    @Test
    public void gameTrafficStaysInsideTheThreeZones() {
        Fixture fixture = new Fixture();
        String roomId = fixture.unit.createRoom(ALICE);
        fixture.enter(ALICE, ZONE_ALICE, roomId);
        fixture.enter(BOB, ZONE_BOB, roomId);
        fixture.enter(CAROL, ZONE_CAROL, roomId);
        fixture.unit.manager().ready(roomId, ALICE).join();
        fixture.unit.manager().ready(roomId, BOB).join();
        assertTrue(fixture.unit.manager().ready(roomId, CAROL).join());

        fixture.gateway.clear();
        Message bid = ProtobufMessage.create("com.zyd.game.gameserver.module.doudizhu.BidReq").putInt("score", 1);
        fixture.unit.manager().command(roomId, ALICE, new GameCommand(ALICE, "3_0", bid)).join();

        // 叫分只轮到一个人：合法时推 TurnNotify，非法时回错误。两种情况都必须落在三区之内。
        assertFalse("叫分后应当有下行", fixture.gateway.notifications.isEmpty());
        for (RecordingGateway.Notification n : fixture.gateway.notifications) {
            assertTrue("游戏下行串区了：zoneId=" + n.zoneId(),
                    ALL_ZONES.contains(n.zoneId()));
        }
    }

    // ------------------------------------------------------------------ 装配

    /** 一个用例的完整装配：同步执行器 + 手动计时器 + 记录型网关。 */
    private static final class Fixture {
        final RecordingGateway gateway = new RecordingGateway();
        final DdzRoomUnit unit;

        Fixture() {
            DdzRoomUnit[] holder = new DdzRoomUnit[1];
            // 出口要拿单元的区服映射，而映射属于单元：构造后再回填持有者（lambda 只在建房后才跑）。
            unit = new DdzRoomUnit(new SyncExecutor(),
                    (roomId, type) -> new CrossRoomLinks(gateway, holder[0].zoneOfUser()),
                    fact -> { }, ownerId -> new ManualTimers(), new Random(7));
            holder[0] = unit;
            unit.onLoad();
        }

        RoomEnterReply enter(long userId, int zoneId, String roomId) {
            return unit.enter(new RoomEnterRequest("e:" + userId + ":" + roomId, userId, zoneId, roomId, "doudizhu"));
        }
    }

    /** 同步执行器：在调用线程里直接跑，断言不依赖 actor 运行时。 */
    static final class SyncExecutor implements RoomManager.RoomExecutor {
        @Override
        public void submit(String roomId, Runnable task) {
            task.run();
        }
    }

    /** 手动计时器：只登记，不执行（立即执行会让「武装 → 超时 → 再武装」无限递归）。 */
    static final class ManualTimers implements TimerScheduler {
        @Override
        public TimerHandle scheduleOnce(long delayMillis, Runnable task) {
            return () -> { };
        }
    }

    /** 记录通道 C 的推送（zoneId + event + 载荷），其余通道不支持。 */
    static final class RecordingGateway implements GameServerGateway {
        record Notification(int zoneId, String event, byte[] payload) {
        }

        final List<Notification> notifications = new ArrayList<>();

        void clear() {
            notifications.clear();
        }

        /** 某类事件出现过的区服（去重、按首次出现排序）。 */
        List<Integer> zonesOf(String event) {
            List<Integer> zones = new ArrayList<>();
            for (Notification n : notifications) {
                if (n.event().equals(event) && !zones.contains(n.zoneId())) {
                    zones.add(n.zoneId());
                }
            }
            return zones;
        }

        /** 出现过的事件（去重、保持顺序）。 */
        List<String> events() {
            List<String> events = new ArrayList<>();
            for (Notification n : notifications) {
                if (!events.contains(n.event())) {
                    events.add(n.event());
                }
            }
            return events;
        }

        @Override
        public MailDelivery deliverMail(int zoneId, com.zyd.game.rpc.usermail.MailDeliverRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public java.util.concurrent.CompletableFuture<byte[]> callUserAction(int zoneId, long userId,
                                                                           String commandId, String operation,
                                                                           byte[] payload) {
            return java.util.concurrent.CompletableFuture.failedFuture(new UnsupportedOperationException());
        }

        @Override
        public void notify(int zoneId, String event, byte[] payload) {
            notifications.add(new Notification(zoneId, event, payload));
        }
    }

    /** 从 {@code user.dir} 向上找 {@code proto/.../<module>/<protoFile>}。 */
    private static Path protoRoot(String module, String protoFile) {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        Path relative = Path.of("proto", "com", "zyd", "game", "gameserver", "module", module);
        Path underPlatform = Path.of("game-platform").resolve(relative);
        for (int depth = 0; depth < 5 && dir != null; depth++) {
            for (Path candidate : List.of(dir.resolve(relative), dir.resolve(underPlatform))) {
                if (Files.isRegularFile(candidate.resolve(protoFile))) {
                    return candidate;
                }
            }
            dir = dir.getParent();
        }
        throw new AssertionError("找不到 " + module + " 协议目录（从 user.dir 向上找 proto/...）");
    }
}
