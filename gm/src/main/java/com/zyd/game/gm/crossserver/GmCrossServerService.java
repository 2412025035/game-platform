package com.zyd.game.gm.crossserver;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;

import com.zyd.game.misc.match.RedisMatchQueueStore;
import com.zyd.game.misc.match.StoredMatchIntent;

/**
 * 跨服匹配队列只读查询的业务逻辑（不含 Spring，便于用替身做 1:1 边界验证）。
 *
 * <p><b>键形状</b>与 {@link RedisMatchQueueStore#key(String, String, int)} 一致：
 * {@code match:<roomType>:<bucket>}（不分组）或 {@code match:<scope>:<roomType>:<bucket>}（按组隔离）。
 * 解析不出来的键仍会列出（scope/roomType/bucket 为 null），但不允许用它查详情（先确认是队列键）。
 *
 * <p><b>脏数据口径</b>：成员编码无法解析时跳过并计入 {@code skippedMalformed}，不让一条坏数据把整页打挂；
 * 队列摘要的队首解析失败时，最早入队时间 / 等待时长返回 null。
 *
 * <p><b>截断</b>：列表最多扫 {@code maxQueues} 个键（达到上限时 {@code truncated=true} 提示可能未列全）；
 * 详情最多返回 {@code maxEntries} 条（{@code truncated = waiting > fetched}）。
 *
 * <p><b>并发</b>：无状态；依赖的 reader 需线程安全（Redis 节点本身线程安全）。
 */
public final class GmCrossServerService {

    private static final String QUEUE_KEY_PREFIX = RedisMatchQueueStore.NAMESPACE + ":";

    private final CrossServerQueueReader reader;

    private final int maxQueues;

    private final int maxEntries;

    private final LongSupplier clockMs;

    public GmCrossServerService(CrossServerQueueReader reader, int maxQueues, int maxEntries, LongSupplier clockMs) {
        this.reader = Objects.requireNonNull(reader, "reader");
        if (maxQueues <= 0) {
            throw new IllegalArgumentException("maxQueues 必须为正：" + maxQueues);
        }
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries 必须为正：" + maxEntries);
        }
        this.maxQueues = maxQueues;
        this.maxEntries = maxEntries;
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    }

    /** 列出当前匹配队列摘要（按队列键字典序）。 */
    public GmCrossServerViews.QueueBoard queues() {
        long now = clockMs.getAsLong();
        List<String> scanned = reader.scanQueueKeys(maxQueues);
        Set<String> unique = new LinkedHashSet<>(scanned == null ? List.of() : scanned);
        boolean scanTruncated = unique.size() >= maxQueues;
        List<String> keys = new ArrayList<>(unique);
        keys.sort(Comparator.naturalOrder());

        List<GmCrossServerViews.QueueSummary> queues = new ArrayList<>(keys.size());
        long totalWaiting = 0L;
        for (String key : keys) {
            long waiting = reader.queueSize(key);
            if (waiting <= 0) {
                // 扫到键到查长度之间队列被清空 / 过期：不展示空壳，避免页面出现 0 人队列。
                continue;
            }
            KeyParts parts = parseKey(key);
            Long oldestAt = oldestEnqueuedAt(key);
            Long oldestWait = oldestAt == null ? null : Math.max(0L, now - oldestAt);
            queues.add(new GmCrossServerViews.QueueSummary(key, parts.scope(), parts.roomType(), parts.bucket(),
                    waiting, oldestAt, oldestWait));
            totalWaiting += waiting;
        }
        return new GmCrossServerViews.QueueBoard(now, maxQueues, scanTruncated, queues.size(), totalWaiting,
                List.copyOf(queues));
    }

    /**
     * 查看单个队列详情。
     *
     * @param key   队列键（必须以 {@code match:} 开头且形状合法）
     * @param limit 最多返回条数；null 用默认上限，超过上限按上限截断
     * @return 队列不存在或为空时为空
     * @throws IllegalArgumentException 键或 limit 不合法（控制器映射成 400）
     */
    public Optional<GmCrossServerViews.QueueDetail> entries(String key, Integer limit) {
        requireQueueKey(key);
        int effectiveLimit = effectiveLimit(limit);
        long waiting = reader.queueSize(key);
        List<String> raw = reader.members(key, effectiveLimit);
        List<String> members = raw == null ? List.of() : raw;
        if (waiting <= 0 && members.isEmpty()) {
            return Optional.empty();
        }
        long now = clockMs.getAsLong();
        List<GmCrossServerViews.QueueEntry> entries = new ArrayList<>(members.size());
        int skipped = 0;
        for (int i = 0; i < members.size(); i++) {
            StoredMatchIntent intent = RedisMatchQueueStore.decode(members.get(i));
            if (intent == null) {
                skipped++;
                continue;
            }
            entries.add(new GmCrossServerViews.QueueEntry(i + 1L, intent.userId(), intent.zoneId(), intent.rating(),
                    RedisMatchQueueStore.bucket(intent.rating()), intent.enqueuedAtMs(),
                    Math.max(0L, now - intent.enqueuedAtMs()), intent.roomType()));
        }
        KeyParts parts = parseKey(key);
        boolean truncated = waiting > members.size();
        return Optional.of(new GmCrossServerViews.QueueDetail(now, key, parts.scope(), parts.roomType(),
                parts.bucket(), waiting, entries.size(), truncated, skipped, List.copyOf(entries)));
    }

    private int effectiveLimit(Integer limit) {
        if (limit == null) {
            return maxEntries;
        }
        if (limit <= 0) {
            throw new IllegalArgumentException("limit 必须为正：" + limit);
        }
        return Math.min(limit, maxEntries);
    }

    private Long oldestEnqueuedAt(String key) {
        List<String> head = reader.members(key, 1);
        if (head == null || head.isEmpty()) {
            return null;
        }
        StoredMatchIntent intent = RedisMatchQueueStore.decode(head.get(0));
        return intent == null ? null : intent.enqueuedAtMs();
    }

    private static void requireQueueKey(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("key 不能为空");
        }
        if (!key.startsWith(QUEUE_KEY_PREFIX)) {
            throw new IllegalArgumentException("只允许查询匹配队列键（" + QUEUE_KEY_PREFIX + " 开头）：" + key);
        }
        KeyParts parts = parseKey(key);
        if (parts.roomType() == null || parts.bucket() == null
                || (parts.hasScope() && parts.scope() == null)) {
            throw new IllegalArgumentException("不是合法的匹配队列键：" + key);
        }
    }

    /** 解析键：失败字段给 null；scope 是否出现由 {@link KeyParts#hasScope()} 区分「不分组」与「非法」。 */
    static KeyParts parseKey(String key) {
        if (key == null || !key.startsWith(QUEUE_KEY_PREFIX)) {
            return KeyParts.invalid();
        }
        String rest = key.substring(QUEUE_KEY_PREFIX.length());
        String[] parts = rest.split(":", -1);
        if (parts.length == 2) {
            return KeyParts.of(null, false, parts[0], parts[1]);
        }
        if (parts.length == 3) {
            return KeyParts.of(parts[0], true, parts[1], parts[2]);
        }
        return KeyParts.invalid();
    }

    /** 队列键解析结果（包内可见：单测直接断言解析边界）。 */
    record KeyParts(String scope, boolean hasScope, String roomType, Integer bucket) {

        static KeyParts of(String scope, boolean hasScope, String roomTypeRaw, String bucketRaw) {
            if (roomTypeRaw == null || roomTypeRaw.isBlank() || roomTypeRaw.indexOf(' ') >= 0) {
                return invalid();
            }
            Integer bucket;
            try {
                bucket = Integer.valueOf(bucketRaw);
            } catch (NumberFormatException e) {
                return invalid();
            }
            if (hasScope && (scope == null || scope.isBlank())) {
                return new KeyParts(null, true, roomTypeRaw, bucket);
            }
            return new KeyParts(scope, hasScope, roomTypeRaw, bucket);
        }

        static KeyParts invalid() {
            return new KeyParts(null, false, null, null);
        }
    }
}
