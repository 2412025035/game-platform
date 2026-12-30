package com.zyd.game.rpc.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.SortedMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

/**
 * {@link RpcMetrics} 的键口径：成功只记调用与耗时，失败按 gRPC 状态码分片。
 *
 * <p>为什么需要它：这两个键名是 GM 读数的契约（{@code rpc.Rpc|CallFailed|<方法>|<状态码>}），
 * 改了键名读数仍然「有值」，只是把 DEADLINE_EXCEEDED 与 UNAVAILABLE 又混回一起。
 */
public class RpcMetricsTest {

    @Test
    public void successShouldRecordCallAndLatencyButNoFailure() {
        RpcMetrics metrics = RpcMetrics.newInstance();
        metrics.record("zyd.rpc.warzone.v1.WarZoneQueryService/GetWarZoneSnapshot", 12L, null);

        SortedMap<String, Long> snapshot = metrics.snapshot();
        assertEquals(Long.valueOf(1L),
                snapshot.get("Rpc|Call|zyd.rpc.warzone.v1.WarZoneQueryService/GetWarZoneSnapshot"));
        assertEquals("耗时是累计毫秒", Long.valueOf(12L),
                snapshot.get("Rpc|CallLatencyMs|zyd.rpc.warzone.v1.WarZoneQueryService/GetWarZoneSnapshot"));
        assertFalse("成功不能出现失败序列", snapshot.keySet().stream().anyMatch(key -> key.contains("CallFailed")));
    }

    @Test
    public void failureShouldBeSplitByStatusCode() {
        RpcMetrics metrics = RpcMetrics.newInstance();
        String method = "zyd.rpc.peer.v1.PeerCallService/Call";
        metrics.record(method, 5L, "DEADLINE_EXCEEDED");
        metrics.record(method, 7L, "DEADLINE_EXCEEDED");
        metrics.record(method, 3L, "UNAVAILABLE");

        SortedMap<String, Long> snapshot = metrics.snapshot();
        assertEquals(Long.valueOf(3L), snapshot.get("Rpc|Call|" + method));
        assertEquals("同一状态码累加", Long.valueOf(2L), snapshot.get("Rpc|CallFailed|" + method + "|DEADLINE_EXCEEDED"));
        assertEquals("不同状态码分开记", Long.valueOf(1L), snapshot.get("Rpc|CallFailed|" + method + "|UNAVAILABLE"));
        assertEquals("耗时累计（失败也算）", Long.valueOf(15L), snapshot.get("Rpc|CallLatencyMs|" + method));
    }

    @Test
    public void seriesCountShouldTrackDistinctKeys() {
        RpcMetrics metrics = RpcMetrics.newInstance();
        metrics.record("svc/M", 1L, null);
        metrics.record("svc/M", 1L, "UNAVAILABLE");
        assertTrue("调用 + 耗时 + 一个失败分片 = 3 个序列（耗时按方法聚合，不按调用分片）",
                metrics.seriesCount() == 3);
    }

    @Test
    public void recordNeverThrowsIntoRpcCallChain() {
        ConcurrentHashMap<String, AtomicLong> failingSeries = new ConcurrentHashMap<String, AtomicLong>() {
            @Override
            public AtomicLong computeIfAbsent(String key,
                    java.util.function.Function<? super String, ? extends AtomicLong> mappingFunction) {
                throw new IllegalStateException("metrics backend unavailable");
            }
        };
        RpcMetrics metrics = new RpcMetrics(failingSeries);
        metrics.record("svc/M", 1L, "UNAVAILABLE");
        assertEquals("监控失败时不应留下半截序列", 0, metrics.seriesCount());
    }
}
