package com.zyd.game.gm.crossserver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

/**
 * 只读查询服务边界：键解析、截断提示、脏成员跳过、等待时长口径与参数校验。
 *
 * <p>用内存替身驱动，不起 Redis：这里要钉的是「页面看到什么」，不是 Redis 命令本身
 * （SCAN / ZCARD 的客户端实现由 data-support 的真 Redis 用例覆盖）。
 */
class GmCrossServerServiceTest {

    private static final long NOW = 10_000L;

    /** 内存队列替身：keys 为扫描可见的键，queues 为各键成员（已按入队顺序）。 */
    static final class FakeReader implements CrossServerQueueReader {

        final List<String> keys = new ArrayList<>();

        final Map<String, List<String>> queues = new LinkedHashMap<>();

        RuntimeException failOnScan;

        RuntimeException failOnMembers;

        @Override
        public List<String> scanQueueKeys(int limit) {
            if (failOnScan != null) {
                throw failOnScan;
            }
            return keys.subList(0, Math.min(limit, keys.size()));
        }

        @Override
        public long queueSize(String key) {
            return queues.getOrDefault(key, List.of()).size();
        }

        @Override
        public List<String> members(String key, int limit) {
            if (failOnMembers != null) {
                throw failOnMembers;
            }
            List<String> members = queues.getOrDefault(key, List.of());
            return members.subList(0, Math.min(limit, members.size()));
        }
    }

    private static GmCrossServerService service(FakeReader reader, int maxQueues, int maxEntries) {
        return new GmCrossServerService(reader, maxQueues, maxEntries, () -> NOW);
    }

    @Test
    void queuesShouldSummarizeScopedAndUnscopedKeysWithTruncationAndDirtyTolerance() {
        FakeReader reader = new FakeReader();
        String scoped = "match:g0:doudizhu:0";
        String otherBucket = "match:g0:doudizhu:1";
        String unscoped = "match:doudizhu:1";
        String malformed = "match:broken";
        reader.keys.addAll(List.of(scoped, otherBucket, unscoped, malformed));
        reader.queues.put(scoped, List.of(
                "101|11|100|9000|doudizhu",
                "102|12|100|9500|doudizhu",
                "103|11|100|9800|doudizhu"));
        // 队首是脏数据：摘要里最早入队/等待时长无法计算，但人数仍按 ZCARD 口径给出。
        reader.queues.put(otherBucket, List.of("dirty", "201|11|400|9200|doudizhu"));
        reader.queues.put(unscoped, List.of("301|13|0|8000|doudizhu"));
        reader.queues.put(malformed, List.of("x"));

        GmCrossServerViews.QueueBoard board = service(reader, 10, 10).queues();

        assertEquals(NOW, board.nowMs());
        assertFalse(board.truncated());
        assertEquals(4, board.queueCount());
        assertEquals(7, board.totalWaiting());
        assertEquals(List.of(
                "match:broken",
                "match:doudizhu:1",
                "match:g0:doudizhu:0",
                "match:g0:doudizhu:1"),
                board.queues().stream().map(GmCrossServerViews.QueueSummary::key).toList());

        GmCrossServerViews.QueueSummary first = board.queues().get(2);
        assertEquals("g0", first.scope());
        assertEquals("doudizhu", first.roomType());
        assertEquals(0, first.ratingBucket());
        assertEquals(3, first.waiting());
        assertEquals(9000L, first.oldestEnqueuedAtMs());
        assertEquals(1000L, first.oldestWaitMs());

        GmCrossServerViews.QueueSummary other = board.queues().get(3);
        assertNull(other.oldestEnqueuedAtMs(), "队首是脏数据时不猜最早入队时间");
        assertNull(other.oldestWaitMs());
        assertEquals(2, other.waiting());

        GmCrossServerViews.QueueSummary plain = board.queues().get(1);
        assertNull(plain.scope(), "不分组键的 scope 为空");
        assertEquals(1, plain.ratingBucket());
        assertEquals(2000L, plain.oldestWaitMs());

        GmCrossServerViews.QueueSummary broken = board.queues().get(0);
        assertNull(broken.scope());
        assertNull(broken.roomType());
        assertNull(broken.ratingBucket());
        assertEquals(1, broken.waiting());
    }

    @Test
    void queuesShouldReportTruncatedWhenScanReachesLimitAndSkipEmptyQueues() {
        FakeReader reader = new FakeReader();
        reader.keys.addAll(List.of("match:g0:doudizhu:0", "match:g0:doudizhu:1", "match:g0:doudizhu:2"));
        reader.queues.put("match:g0:doudizhu:0", List.of("1|11|0|9000|doudizhu"));
        reader.queues.put("match:g0:doudizhu:1", List.of());
        reader.queues.put("match:g0:doudizhu:2", List.of("2|11|0|9000|doudizhu"));

        GmCrossServerViews.QueueBoard board = service(reader, 2, 10).queues();

        assertTrue(board.truncated(), "扫满上限要提示可能未列全");
        assertEquals(2, board.maxQueues());
        assertEquals(1, board.queueCount());
        assertEquals(1, board.totalWaiting());
    }

    @Test
    void queuesShouldSkipQueueEmptiedBetweenScanAndCount() {
        FakeReader reader = new FakeReader();
        reader.keys.addAll(List.of("match:g0:doudizhu:0", "match:g0:doudizhu:1"));
        reader.queues.put("match:g0:doudizhu:0", List.of());
        reader.queues.put("match:g0:doudizhu:1", List.of("2|11|0|9000|doudizhu"));

        GmCrossServerViews.QueueBoard board = service(reader, 10, 10).queues();

        assertEquals(1, board.queueCount());
        assertEquals("match:g0:doudizhu:1", board.queues().get(0).key());
    }

    @Test
    void entriesShouldDecodePositionsWaitTimesBucketsAndTruncate() {
        FakeReader reader = new FakeReader();
        String key = "match:g0:doudizhu:1";
        reader.queues.put(key, List.of(
                "101|11|400|9000|doudizhu",
                "102|12|450|9200|doudizhu",
                "103|11|399|9800|doudizhu"));

        Optional<GmCrossServerViews.QueueDetail> maybe = service(reader, 10, 10).entries(key, 2);

        assertTrue(maybe.isPresent());
        GmCrossServerViews.QueueDetail detail = maybe.get();
        assertEquals(3, detail.waiting());
        assertEquals(2, detail.returned());
        assertTrue(detail.truncated());
        assertEquals(0, detail.skippedMalformed());
        assertEquals("g0", detail.scope());
        assertEquals("doudizhu", detail.roomType());
        assertEquals(1, detail.ratingBucket());
        assertEquals(2, detail.entries().size());

        GmCrossServerViews.QueueEntry first = detail.entries().get(0);
        assertEquals(1, first.position());
        assertEquals(101L, first.userId());
        assertEquals(11, first.zoneId());
        assertEquals(400, first.rating());
        assertEquals(1, first.ratingBucket());
        assertEquals(9000L, first.enqueuedAtMs());
        assertEquals(1000L, first.waitMs());
        assertEquals("doudizhu", first.roomType());

        GmCrossServerViews.QueueEntry second = detail.entries().get(1);
        assertEquals(2, second.position());
        assertEquals(800L, second.waitMs());
        assertEquals(1, second.ratingBucket());
    }

    @Test
    void entriesShouldSkipMalformedMembersButKeepQueuePositions() {
        FakeReader reader = new FakeReader();
        String key = "match:g0:doudizhu:0";
        reader.queues.put(key, List.of("dirty", "101|11|0|9000|doudizhu", "1|2|3"));

        GmCrossServerViews.QueueDetail detail = service(reader, 10, 10).entries(key, 10).orElseThrow();

        assertEquals(3, detail.waiting());
        assertEquals(1, detail.returned());
        assertFalse(detail.truncated(), "全部成员都已取回，只是有脏数据，不是截断");
        assertEquals(2, detail.skippedMalformed());
        assertEquals(2, detail.entries().get(0).position());
    }

    @Test
    void entriesShouldReturnEmptyWhenQueueMissingAndRejectNonQueueKeys() {
        FakeReader reader = new FakeReader();
        GmCrossServerService service = service(reader, 10, 10);

        assertTrue(service.entries("match:g0:doudizhu:0", null).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> service.entries(" ", null));
        assertThrows(IllegalArgumentException.class, () -> service.entries(null, null));
        assertThrows(IllegalArgumentException.class, () -> service.entries("session:abc", null));
        assertThrows(IllegalArgumentException.class, () -> service.entries("match:onlyone", null));
        assertThrows(IllegalArgumentException.class, () -> service.entries("match::doudizhu:0", null));
        assertThrows(IllegalArgumentException.class, () -> service.entries("match:g0:doudizhu:x", null));
        assertThrows(IllegalArgumentException.class, () -> service.entries("match:g0:doudizhu:0", 0));
        assertThrows(IllegalArgumentException.class, () -> service.entries("match:g0:doudizhu:0", -1));
    }

    @Test
    void entriesShouldClampLimitToMaxEntries() {
        FakeReader reader = new FakeReader();
        String key = "match:g0:doudizhu:0";
        List<String> queue = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            queue.add((100L + i) + "|11|0|9000|doudizhu");
        }
        reader.queues.put(key, queue);

        GmCrossServerViews.QueueDetail detail = service(reader, 10, 3).entries(key, 99).orElseThrow();

        assertEquals(3, detail.returned());
        assertTrue(detail.truncated());
        assertEquals(5, detail.waiting());
    }

    @Test
    void constructorShouldRejectNonPositiveLimits() {
        FakeReader reader = new FakeReader();
        assertThrows(IllegalArgumentException.class,
                () -> new GmCrossServerService(reader, 0, 10, () -> NOW));
        assertThrows(IllegalArgumentException.class,
                () -> new GmCrossServerService(reader, 10, 0, () -> NOW));
    }

    @Test
    void propertiesShouldApplyDefaultsAndCaps() {
        GmCrossServerProperties defaults = new GmCrossServerProperties(false, null, 0, 0);
        assertEquals(GmCrossServerProperties.DEFAULT_MAX_QUEUES, defaults.maxQueues());
        assertEquals(GmCrossServerProperties.DEFAULT_MAX_ENTRIES, defaults.maxEntries());

        GmCrossServerProperties capped = new GmCrossServerProperties(true, null, 99_999, 99_999);
        assertEquals(GmCrossServerProperties.MAX_QUEUES_LIMIT, capped.maxQueues());
        assertEquals(GmCrossServerProperties.MAX_ENTRIES_LIMIT, capped.maxEntries());
    }
}
