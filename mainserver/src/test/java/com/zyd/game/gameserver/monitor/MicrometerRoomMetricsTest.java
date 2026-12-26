package com.zyd.game.gameserver.monitor;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;

/**
 * {@link MicrometerRoomMetrics}：设计 §10 的九个指标是否按正确的类型与标签暴露。
 *
 * <p>最容易静默出错的两处：① {@code room.active} 必须是 Gauge（读实时计数），不是 Counter；
 * ② 按原因 / 错误码 / 房型分标签，不能所有事件挤在同一条序列上。
 */
public class MicrometerRoomMetricsTest {

    private SimpleMeterRegistry registry;
    private MicrometerRoomMetrics metrics;

    @Before
    public void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new MicrometerRoomMetrics(registry);
    }

    @After
    public void tearDown() {
        registry.close();
    }

    private double count(String name, String... tags) {
        return registry.get(name).tags(tags).counter().count();
    }

    @Test
    public void activeRoomsAreGaugeNotCounter() {
        AtomicLong active = new AtomicLong(2);
        metrics.bindActiveRooms(active::get);

        assertEquals(2.0, registry.get("room.active").gauge().value(), 0.0001);
        active.set(0);
        assertEquals(0.0, registry.get("room.active").gauge().value(), 0.0001);
        active.set(5);
        assertEquals(5.0, registry.get("room.active").gauge().value(), 0.0001);
    }

    @Test
    public void lifecycleCountersAreTaggedByRoomTypeAndReason() {
        metrics.roomCreated("doudizhu");
        metrics.roomCreated("other");
        metrics.roomDismissed("doudizhu", "empty");
        metrics.roomDismissed("doudizhu", "emptyReclaim");
        metrics.roomDismissed("doudizhu", "emptyReclaim");
        metrics.gameStarted("doudizhu");
        metrics.gameSettled("doudizhu", 1_000L);

        assertEquals(1.0, count("room.created", "roomType", "doudizhu"), 0.0001);
        assertEquals(1.0, count("room.created", "roomType", "other"), 0.0001);
        assertEquals(1.0, count("room.dismissed", "roomType", "doudizhu", "reason", "empty"), 0.0001);
        assertEquals(2.0, count("room.dismissed", "roomType", "doudizhu", "reason", "emptyReclaim"), 0.0001);
        assertEquals(1.0, count("game.started", "roomType", "doudizhu"), 0.0001);
        assertEquals(1.0, count("game.settled", "roomType", "doudizhu"), 0.0001);
    }

    @Test
    public void gameDurationIsTimerWithCountAndSum() {
        metrics.gameSettled("doudizhu", 2_500L);
        metrics.gameSettled("doudizhu", 1_500L);

        io.micrometer.core.instrument.Timer timer = registry.get("game.duration").tag("roomType", "doudizhu").timer();
        assertEquals(2L, timer.count());
        assertEquals(4_000.0, timer.totalTime(TimeUnit.MILLISECONDS), 0.0001);
    }

    @Test
    public void rejectedCommandsAreSplitByResultCode() {
        metrics.cmdRejected(4);
        metrics.cmdRejected(4);
        metrics.cmdRejected(5);

        assertEquals(2.0, count("cmd.rejected", "code", "4"), 0.0001);
        assertEquals(1.0, count("cmd.rejected", "code", "5"), 0.0001);
    }

    @Test
    public void trusteeIsCountedBySeatAndStaleTimersByOccurrence() {
        metrics.trusteeActivated(2);
        metrics.trusteeActivated(1);
        metrics.timerStaleDropped();
        metrics.timerStaleDropped();

        assertEquals(3.0, registry.get("trustee.activated").counter().count(), 0.0001);
        assertEquals(2.0, registry.get("timer.stale_dropped").counter().count(), 0.0001);
    }
}
