package com.zyd.game.crossserver.room;

import java.util.Random;
import java.util.random.RandomGenerator;

import com.zyd.game.crossserver.CrossServerMetrics;
import com.zyd.game.misc.room.core.RoomMetrics;
import com.zyd.game.misc.room.core.TimerScheduler;
import com.zyd.game.misc.room.plugin.GamePlugins;
import com.zyd.game.misc.room.runtime.LinksFactory;
import com.zyd.game.misc.room.runtime.RoomExecutor;
import com.zyd.game.misc.room.runtime.RoomManager;
import com.zyd.game.misc.room.runtime.SettlementPort;
import com.zyd.game.rpc.match.RoomCreateReply;
import com.zyd.game.rpc.match.RoomCreateRequest;
import com.zyd.game.rpc.ticket.RoomTicketStore;

/** room 测试的单一装配入口：真实 RoomManager + 可注入的测试出口与计时器。 */
final class RoomTestFixtures {

    private RoomTestFixtures() {
    }

    static RoomUnit unit(RoomExecutor executor, LinksFactory links, SettlementPort settlement,
                         TimerScheduler.Factory timers, RandomGenerator random) {
        return unit(executor, links, settlement, timers, random, 0L, RoomMetrics.NOOP, null, null);
    }

    static RoomUnit unit(RoomExecutor executor, LinksFactory links, SettlementPort settlement,
                         TimerScheduler.Factory timers, RandomGenerator random, long ownerEpoch,
                         RoomMetrics metrics) {
        return unit(executor, links, settlement, timers, random, ownerEpoch, metrics, null, null);
    }

    static RoomUnit unit(RoomExecutor executor, LinksFactory links, SettlementPort settlement,
                         TimerScheduler.Factory timers, RandomGenerator random, long ownerEpoch,
                         RoomMetrics metrics, RoomTicketStore ticketStore, CrossServerMetrics serverMetrics) {
        RoomManager manager = new RoomManager(executor, links, settlement, timers,
                System::currentTimeMillis, random, metrics == null ? RoomMetrics.NOOP : metrics);
        return new RoomUnit(manager, GamePlugins.load(), ownerEpoch, ticketStore, serverMetrics);
    }

    static String createRoom(RoomUnit unit, long ownerUserId) {
        return createRoom(unit, "doudizhu", ownerUserId);
    }

    static String createRoom(RoomUnit unit, String roomType, long ownerUserId) {
        String matchId = "test-match-" + System.nanoTime() + "-" + new Random().nextInt(1_000_000);
        RoomCreateReply reply = unit.create(new RoomCreateRequest("create:" + matchId, matchId,
                roomType, ownerUserId));
        if (!reply.created()) {
            throw new AssertionError("建房失败：" + reply.reason());
        }
        return reply.roomId();
    }
}
