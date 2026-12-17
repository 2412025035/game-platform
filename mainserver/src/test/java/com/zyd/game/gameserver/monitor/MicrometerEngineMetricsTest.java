package com.zyd.game.gameserver.monitor;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * {@link MicrometerEngineMetrics} 的类型语义与标签隔离。
 *
 * <p>最容易静默出错的两处：① 会话数误用 Counter（只增不减，关服后仍显示在线）；
 * ② 所有 msgType 共用一个标签（协议流量无法拆分）。这里对两者都有直接断言。
 */
public class MicrometerEngineMetricsTest {

    private SimpleMeterRegistry registry;

    private MicrometerEngineMetrics metrics;

    @Before
    public void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new MicrometerEngineMetrics(registry);
    }

    @After
    public void tearDown() {
        registry.close();
    }

    @Test
    public void sessionsAreGaugeNotCounter() {
        metrics.onSessionOpened();
        metrics.onSessionOpened();
        metrics.onSessionClosed();

        Gauge gauge = registry.get("game.engine.sessions.active").gauge();
        assertEquals(1.0, gauge.value(), 0.0001);
        assertEquals(1L, metrics.activeSessionCount());

        metrics.onSessionClosed();
        assertEquals(0.0, gauge.value(), 0.0001);
    }

    @Test
    public void inboundFramesAndBytesAreCountedPerMsgType() {
        metrics.onInboundFrame((byte) 2, 100);
        metrics.onInboundFrame((byte) 2, 50);
        metrics.onInboundFrame((byte) 4, 30);

        assertEquals(2.0, counter("game.engine.inbound.frames", "msg_type", "2"), 0.0001);
        assertEquals(150.0, counter("game.engine.inbound.bytes", "msg_type", "2"), 0.0001);
        assertEquals(1.0, counter("game.engine.inbound.frames", "msg_type", "4"), 0.0001);
        assertEquals(30.0, counter("game.engine.inbound.bytes", "msg_type", "4"), 0.0001);
    }

    @Test
    public void outboundResponsesAndRecipientsHaveDifferentSemantics() {
        metrics.onOutboundFrame((byte) 0, 3);
        metrics.onOutboundFrame((byte) 0, 1);

        // 响应 2 次，收件人 4 人次；两者不能相加或混用。
        assertEquals(2.0, counter("game.engine.outbound.responses", "msg_type", "0"), 0.0001);
        assertEquals(4.0, counter("game.engine.outbound.recipients", "msg_type", "0"), 0.0001);

        metrics.onOutboundBytes(120);
        metrics.onOutboundBytes(80);
        assertEquals(200.0, registry.get("game.engine.outbound.bytes").counter().count(), 0.0001);
    }

    @Test
    public void requestTimerSeparatesSuccessAndFailure() {
        metrics.onRequestHandled((byte) 2, TimeUnit.MILLISECONDS.toNanos(10), true);
        metrics.onRequestHandled((byte) 2, TimeUnit.MILLISECONDS.toNanos(30), true);
        metrics.onRequestHandled((byte) 2, TimeUnit.MILLISECONDS.toNanos(50), false);

        Timer ok = registry.get("game.engine.request.duration")
                .tag("msg_type", "2").tag("success", "true").timer();
        Timer failed = registry.get("game.engine.request.duration")
                .tag("msg_type", "2").tag("success", "false").timer();
        assertEquals(2L, ok.count());
        assertEquals(TimeUnit.MILLISECONDS.toNanos(40), ok.totalTime(TimeUnit.NANOSECONDS), 1_000_000);
        assertEquals(1L, failed.count());
        assertEquals(TimeUnit.MILLISECONDS.toNanos(50), failed.totalTime(TimeUnit.NANOSECONDS), 1_000_000);
    }

    @Test
    public void rejectionAndCleartextAreCounted() {
        metrics.onRequestRejected();
        metrics.onRequestRejected();
        metrics.onCleartextCmdPbRequest((byte) 2);

        assertEquals(2.0, registry.get("game.engine.requests.rejected").counter().count(), 0.0001);
        assertEquals(1.0, counter("game.engine.cleartext.cmdpb.requests", "msg_type", "2"), 0.0001);
    }

    @Test
    public void compressionSeparatesAcceptedAndRejected() {
        metrics.onCompressedFrame(true, 100, 500);
        metrics.onCompressedFrame(true, 120, 600);
        metrics.onCompressedFrame(false, 80, 0);

        assertEquals(2.0, registry.get("game.engine.compressed.frames")
                .tag("result", "ok").counter().count(), 0.0001);
        assertEquals(1.0, registry.get("game.engine.compressed.frames")
                .tag("result", "rejected").counter().count(), 0.0001);
        assertEquals(220.0, registry.get("game.engine.compressed.wire.bytes")
                .tag("result", "ok").counter().count(), 0.0001);
        assertEquals(1100.0, registry.get("game.engine.compressed.plain.bytes")
                .tag("result", "ok").counter().count(), 0.0001);
        assertEquals(80.0, registry.get("game.engine.compressed.wire.bytes")
                .tag("result", "rejected").counter().count(), 0.0001);
    }

    @Test
    public void allCallbacksAreSafeWithExtremeValues() {
        // 负数/0 字节不应产生负计数；会话不平衡允许为负（暴露接线缺陷），但不能抛。
        metrics.onInboundFrame((byte) -1, -5);
        metrics.onOutboundFrame((byte) 127, -1);
        metrics.onOutboundBytes(-1);
        metrics.onCompressedFrame(false, -1, -1);
        metrics.onSessionClosed();
        assertEquals(-1L, metrics.activeSessionCount());
    }

    private double counter(String name, String... tags) {
        Counter counter = registry.get(name).tags(tags).counter();
        return counter.count();
    }
}
