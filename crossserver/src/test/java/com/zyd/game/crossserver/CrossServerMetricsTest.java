package com.zyd.game.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.zyd.game.base.util.LogLevel;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** {@link CrossServerMetrics}：日志 + Micrometer 双出口与热路径不抛异常。 */
public class CrossServerMetricsTest {

    @Test
    public void logsKeepEventNamesWhenNoRegistry() {
        List<String> events = new ArrayList<>();
        CrossServerMetrics metrics = CrossServerMetrics.logsOnly((level, event, fields) ->
                events.add(level + ":" + event));

        metrics.roomCreated("doudizhu");
        metrics.roomDismissed("doudizhu", "emptyReclaim");
        metrics.gameStarted("doudizhu");
        metrics.gameSettled("doudizhu", 1_500L);
        metrics.ticketConsumed("ok");
        metrics.leaseFenced("ddz-room");
        metrics.unitLoaded("ddz-room");

        assertTrue(events.contains("INFO:crossserver.room.created"));
        assertTrue(events.contains("INFO:crossserver.room.dismissed"));
        assertTrue(events.contains("INFO:crossserver.game.started"));
        assertTrue(events.contains("INFO:crossserver.game.settled"));
        assertTrue(events.contains("DEBUG:crossserver.ticket.consumed"));
        assertTrue(events.contains("INFO:crossserver.lease.fenced"));
        assertTrue(events.contains("INFO:crossserver.unit.loaded"));
        assertEquals("没有 registry 时也要维护存活数", 0L, metrics.activeRooms());
    }

    @Test
    public void roomLifecycleIsExportedToMicrometerAndGauge() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        CrossServerMetrics metrics = new CrossServerMetrics(registry, null);

        metrics.roomCreated("doudizhu");
        metrics.roomCreated("doudizhu");
        assertEquals(2L, metrics.activeRooms());
        assertEquals(2.0, registry.get("crossserver.room.active").gauge().value(), 0.0);
        assertEquals(2.0, registry.get("crossserver.room.created").tag("roomType", "doudizhu")
                .counter().count(), 0.0);

        metrics.roomDismissed("doudizhu", "empty");
        metrics.roomDismissed("doudizhu", "empty");
        assertEquals(0L, metrics.activeRooms());
        assertEquals(0.0, registry.get("crossserver.room.active").gauge().value(), 0.0);
        assertEquals(2.0, registry.get("crossserver.room.dismissed")
                .tag("roomType", "doudizhu").tag("reason", "empty").counter().count(), 0.0);

        metrics.gameStarted("doudizhu");
        metrics.gameSettled("doudizhu", 2_500L);
        assertEquals(1.0, registry.get("crossserver.game.started").tag("roomType", "doudizhu")
                .counter().count(), 0.0);
        assertEquals(1.0, registry.get("crossserver.game.settled").tag("roomType", "doudizhu")
                .counter().count(), 0.0);
        assertEquals(1, registry.get("crossserver.game.duration").tag("roomType", "doudizhu")
                .timer().count());
        assertEquals(2_500.0, registry.get("crossserver.game.duration").tag("roomType", "doudizhu")
                .timer().totalTime(TimeUnit.MILLISECONDS), 0.5);

        metrics.cmdRejected(7);
        metrics.trusteeActivated(2);
        metrics.trusteeActivated(0);
        metrics.timerStaleDropped();
        assertEquals(1.0, registry.get("crossserver.cmd.rejected").tag("code", "7").counter().count(), 0.0);
        assertEquals(2.0, registry.get("crossserver.trustee.activated").counter().count(), 0.0);
        assertEquals(1.0, registry.get("crossserver.timer.stale_dropped").counter().count(), 0.0);
    }

    @Test
    public void matchTicketLeaseAndSettlementMetricsAreExported() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        CrossServerMetrics metrics = new CrossServerMetrics(registry, null);

        metrics.matchJoined("queued");
        metrics.matchJoined("matched");
        metrics.matchJoined("rejected");
        metrics.matchCancelled("cancelled");
        metrics.matchWait("doudizhu", 800L);
        metrics.matchTable();
        metrics.matchClaimConflict();
        metrics.matchFanoutFailed();
        metrics.ticketConsumed("replayed");
        metrics.leaseFenced("ddz-room");
        metrics.unitLoaded("ddz-room");
        metrics.settlementForward("done");
        metrics.settlementForward("failed");

        assertEquals(1.0, registry.get("crossserver.match.join").tag("result", "queued").counter().count(), 0.0);
        assertEquals(1.0, registry.get("crossserver.match.join").tag("result", "matched").counter().count(), 0.0);
        assertEquals(1.0, registry.get("crossserver.match.join").tag("result", "rejected").counter().count(), 0.0);
        assertEquals(1.0, registry.get("crossserver.match.cancel").tag("result", "cancelled").counter().count(), 0.0);
        assertEquals(1, registry.get("crossserver.match.wait").tag("roomType", "doudizhu").timer().count());
        assertEquals(800.0, registry.get("crossserver.match.wait").tag("roomType", "doudizhu")
                .timer().totalTime(TimeUnit.MILLISECONDS), 0.5);
        assertEquals(1.0, registry.get("crossserver.match.table").counter().count(), 0.0);
        assertEquals(1.0, registry.get("crossserver.match.claim.conflict").counter().count(), 0.0);
        assertEquals(1.0, registry.get("crossserver.match.fanout.failed").counter().count(), 0.0);
        assertEquals(1.0, registry.get("crossserver.ticket.consumed").tag("result", "replayed")
                .counter().count(), 0.0);
        assertEquals(1.0, registry.get("crossserver.lease.fenced").tag("purpose", "ddz-room")
                .counter().count(), 0.0);
        assertEquals(1.0, registry.get("crossserver.unit.loaded").tag("purpose", "ddz-room")
                .counter().count(), 0.0);
        assertEquals(1.0, registry.get("crossserver.settlement.forward").tag("result", "done")
                .counter().count(), 0.0);
        assertEquals(1.0, registry.get("crossserver.settlement.forward").tag("result", "failed")
                .counter().count(), 0.0);
    }

    @Test
    public void failingRegistryNeverBreaksCallers() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry() {
            @Override
            protected io.micrometer.core.instrument.Counter newCounter(io.micrometer.core.instrument.Meter.Id id) {
                throw new IllegalStateException("registry broken");
            }
        };
        CrossServerMetrics metrics = new CrossServerMetrics(registry, null);
        metrics.roomCreated("doudizhu");
        metrics.matchJoined("matched");
        metrics.ticketConsumed("ok");
        assertEquals("观测失败被吞掉，业务计数仍维护", 1L, metrics.activeRooms());
        assertTrue(registry.find("crossserver.room.created").counter() == null);
        // 日志出口不受影响（level/event 至少能记录）
        CrossServerMetrics logsOnly = CrossServerMetrics.logsOnly((level, event, fields) -> {
        });
        logsOnly.roomDismissed("doudizhu", null);
    }
}
