package com.zyd.game.gameserver.monitor;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/**
 * {@link LegacySeriesBridge} 的键路径映射、单位换算与「同步两次不翻倍」。
 */
public class LegacySeriesBridgeTest {

    private SimpleMeterRegistry registry;

    private FakeReader engine;

    private FakeReader rpc;

    private LegacySeriesBridge bridge;

    @Before
    public void setUp() {
        registry = new SimpleMeterRegistry();
        engine = new FakeReader();
        rpc = new FakeReader();
        EngineCounterSink sink = new EngineCounterSink(64);
        bridge = new LegacySeriesBridge(registry, sink, engine, rpc);
    }

    @After
    public void tearDown() {
        registry.close();
    }

    @Test
    public void schedulerKeysMapToMetricsAndLabels() {
        engine.put("SchedulerStatus|main|DailyJob|SubmitTaskNum", 7);
        engine.put("SchedulerStatus|main|DailyJob|FinishedTaskNum", 5);
        engine.put("SchedulerStatus|main|DailyJob|RunningTaskCostTimeNS", 2_000_000_000L);
        engine.put("SchedulerStatus|main|DailyJob|TaskAsyncDelayTimeNS", 500_000_000L);

        bridge.sync();

        assertEquals(7.0, counter("game.scheduler.submitted",
                "scheduler", "main", "job", "DailyJob"), 0.0001);
        assertEquals(5.0, counter("game.scheduler.finished",
                "scheduler", "main", "job", "DailyJob"), 0.0001);
        assertEquals(2.0, counter("game.scheduler.running.seconds",
                "scheduler", "main", "job", "DailyJob"), 0.0001);
        assertEquals(0.5, counter("game.scheduler.async.delay.seconds",
                "scheduler", "main", "job", "DailyJob"), 0.0001);
    }

    @Test
    public void syncTwiceDoesNotDoubleCount() {
        engine.put("SchedulerStatus|main|Job|SubmitTaskNum", 3);
        bridge.sync();
        bridge.sync();

        // FunctionCounter 每次读取都直接调 supplier，注册一次；重复 sync 不能再注册一个
        // 同名同标签的 meter（Micrometer 会返回同一个），读数仍是 3 而不是 6。
        assertEquals(3.0, counter("game.scheduler.submitted",
                "scheduler", "main", "job", "Job"), 0.0001);
        assertEquals(1, registry.find("game.scheduler.submitted").meters().size());
    }

    @Test
    public void newValueIsObservedWithoutReRegistration() {
        String key = "SchedulerStatus|main|Job|SubmitTaskNum";
        engine.put(key, 1);
        bridge.sync();
        assertEquals(1.0, counter("game.scheduler.submitted",
                "scheduler", "main", "job", "Job"), 0.0001);

        engine.put(key, 9);
        bridge.sync();
        assertEquals(9.0, counter("game.scheduler.submitted",
                "scheduler", "main", "job", "Job"), 0.0001);
    }

    @Test
    public void rpcKeysSplitServiceMethodAndStatus() {
        rpc.put("Rpc|Call|helloworld.Greeter/SayHello", 11);
        rpc.put("Rpc|CallFailed|helloworld.Greeter/SayHello|DEADLINE_EXCEEDED", 2);
        rpc.put("Rpc|CallLatencyMs|helloworld.Greeter/SayHello", 2500);

        bridge.sync();

        assertEquals(11.0, counter("game.rpc.calls",
                "service", "helloworld.Greeter", "method", "SayHello"), 0.0001);
        assertEquals(2.0, counter("game.rpc.call.failures",
                "service", "helloworld.Greeter", "method", "SayHello",
                "status", "DEADLINE_EXCEEDED"), 0.0001);
        assertEquals(2.5, counter("game.rpc.call.latency.seconds",
                "service", "helloworld.Greeter", "method", "SayHello"), 0.0001);
    }

    @Test
    public void malformedKeyIsSkippedNotThrown() {
        engine.put("Unexpected|shape", 1);
        rpc.put("Rpc|Unknown|x/y", 1);
        bridge.sync();

        // 再 sync 一次也不能抛；跳过计数可见（同一坏键只计一次）。
        bridge.sync();
        assertEquals(2.0, registry.get("game.counter.bridge.skipped").gauge().value(), 0.0001);
    }

    @Test
    public void splitPreservesEmptySegments() {
        assertArrayEquals(new String[] {"a", "", "c"}, LegacySeriesBridge.split("a||c"));
        assertArrayEquals(new String[] {"a"}, LegacySeriesBridge.split("a"));
    }

    private double counter(String name, String... tags) {
        return registry.get(name).tags(tags).functionCounter().count();
    }

    private static final class FakeReader implements LegacySeriesBridge.SeriesReader {

        private final SortedMap<String, AtomicLong> values = new TreeMap<String, AtomicLong>();

        void put(String key, long value) {
            values.put(key, new AtomicLong(value));
        }

        @Override
        public Map<String, Long> snapshot() {
            Map<String, Long> copy = new HashMap<String, Long>();
            for (Map.Entry<String, AtomicLong> e : values.entrySet()) {
                copy.put(e.getKey(), e.getValue().get());
            }
            return copy;
        }

        @Override
        public long value(String key) {
            AtomicLong value = values.get(key);
            return value == null ? 0L : value.get();
        }
    }
}
