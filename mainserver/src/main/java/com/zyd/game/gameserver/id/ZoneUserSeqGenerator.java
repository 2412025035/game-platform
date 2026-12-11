package com.zyd.game.gameserver.id;

import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

import com.zyd.game.gameserver.zone.config.ZoneUserIdCodec;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>按区号发玩家序号</b>：每区一条号段行，内存批发一段、用完再取。
 *
 * <p><b>为什么不用数据库自增</b>：自增要求「插入后立刻拿回 id」，而玩家 id 必须在插入<b>之前</b>
 * 就确定（它是 {@code user_z<zoneId>} 路由的输入、也要写进跨服消息）。而且自增拿回 id 只能同步写，
 * 天然没有刷库节奏可调。
 *
 * <p><b>号段怎么发</b>（表结构见 {@code game-platform/db/schema/05-resource.schema.sql} 的 {@code zone_user_seq}）：
 * <ol>
 *   <li>行不存在先 {@code INSERT IGNORE ... VALUES (?, 1)}；</li>
 *   <li>{@code SELECT next_seq} 拿到本段起点；</li>
 *   <li>用<b>条件更新</b> {@code UPDATE ... SET next_seq = ? WHERE zone_id = ? AND next_seq = ?} 抢占这一段
 *       —— 影响 0 行说明别的进程先抢到了，重读重试。</li>
 * </ol>
 * 断电/崩溃只会浪费当前未用完的那一段（最多 {@code step} 个号），<b>绝不会重复发号</b>。
 *
 * <p><b>溢出绝不串区</b>：段尾被截到 {@link ZoneUserIdCodec#MAX_SEQ_PER_ZONE}；再要号时抛
 * {@link IllegalStateException}。若图省事直接加，号会进到下一个区号的号段里，
 * 表现是「两个区的玩家 id 混在一起」，而且没有任何日志。
 *
 * <p><b>并发</b>：每个区号一把 {@link ReentrantLock}（<b>不用 {@code synchronized}</b>，本模块约定），
 * 只在「取号 / 换段」时持有；不同区号互不阻塞。多进程之间靠上面的条件更新互斥。
 */
public final class ZoneUserSeqGenerator {

    /** 默认一次批发的号数：号段表的写频率 = 注册速率 / step。 */
    public static final int DEFAULT_STEP = 1000;

    /** 条件更新连续失败的最大重试次数；超过说明有异常高的并发或配置错误，必须报出来。 */
    private static final int MAX_CAS_ATTEMPTS = 16;

    private static final String SQL_INSERT = "INSERT IGNORE INTO zone_user_seq(zone_id, next_seq) VALUES (?, 1)";

    private static final String SQL_SELECT = "SELECT next_seq FROM zone_user_seq WHERE zone_id = ?";

    private static final String SQL_CAS = "UPDATE zone_user_seq SET next_seq = ? WHERE zone_id = ? AND next_seq = ?";

    private final SqlExecutor executor;

    private final int step;

    private final ConcurrentHashMap<Integer, ZoneBucket> buckets = new ConcurrentHashMap<Integer, ZoneBucket>();

    public ZoneUserSeqGenerator(SqlExecutor executor) {
        this(executor, DEFAULT_STEP);
    }

    /**
     * @param executor 号段表所在的库（{@code zone_user_seq}）
     * @param step     每次批发的号数，必须为正
     */
    public ZoneUserSeqGenerator(SqlExecutor executor, int step) {
        if (executor == null) {
            throw new IllegalArgumentException("<ZoneUserSeqGenerator> executor 不能为 null");
        }
        if (step < 1) {
            throw new IllegalArgumentException("<ZoneUserSeqGenerator> step 必须为正：step=" + step);
        }
        this.executor = executor;
        this.step = step;
    }

    /**
     * 取下一个玩家 id。
     *
     * @throws IllegalArgumentException 区号越界（见 {@link ZoneUserIdCodec#encode(int, long)}）
     * @throws IllegalStateException    该区号号段用尽
     */
    public long nextUserId(int originZoneId) {
        return ZoneUserIdCodec.encode(originZoneId, nextSeq(originZoneId));
    }

    /**
     * 取下一个区内序号。
     *
     * @throws IllegalArgumentException 区号越界
     * @throws IllegalStateException    该区号号段用尽（{@code seq} 已到 {@link ZoneUserIdCodec#MAX_SEQ_PER_ZONE}）
     */
    public long nextSeq(int originZoneId) {
        if (originZoneId < 1 || originZoneId > ZoneUserIdCodec.MAX_ZONE_ID) {
            throw new IllegalArgumentException("<ZoneUserSeqGenerator> 原始区号越界：originZoneId=" + originZoneId
                    + "，允许范围 1~" + ZoneUserIdCodec.MAX_ZONE_ID);
        }
        ZoneBucket bucket = buckets.computeIfAbsent(Integer.valueOf(originZoneId), key -> new ZoneBucket());
        bucket.lock.lock();
        try {
            if (bucket.next < bucket.limit) {
                return bucket.next++;
            }
            long[] segment = reserveSegment(originZoneId);
            bucket.next = segment[0];
            bucket.limit = segment[1];
            return bucket.next++;
        } finally {
            bucket.lock.unlock();
        }
    }

    /**
     * 从号段表抢一段 {@code [start, end)}。
     *
     * <p>锁只在进程内；跨进程的正确性来自 {@link #SQL_CAS} 的「值没变才更新」。
     */
    private long[] reserveSegment(int originZoneId) {
        executor.update(SQL_INSERT, originZoneId);
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            OptionalLong current = executor.queryLong(SQL_SELECT, originZoneId);
            if (!current.isPresent()) {
                // 行被人删了（或刚才的 INSERT IGNORE 没生效）→ 补一行再重试
                executor.update(SQL_INSERT, originZoneId);
                continue;
            }
            long start = current.getAsLong();
            if (start < 1) {
                throw new IllegalStateException("<ZoneUserSeqGenerator> 号段表的 next_seq 非法（必须 >= 1）：zoneId="
                        + originZoneId + " next_seq=" + start + "。先修数据，不要靠重试绕过");
            }
            if (start > ZoneUserIdCodec.MAX_SEQ_PER_ZONE) {
                throw new IllegalStateException("<ZoneUserSeqGenerator> 区号号段已用尽：zoneId=" + originZoneId
                        + " next_seq=" + start + " 上限=" + ZoneUserIdCodec.MAX_SEQ_PER_ZONE
                        + "。绝不允许进位到下一个区号的号段");
            }
            long end = Math.min(start + step, ZoneUserIdCodec.MAX_SEQ_PER_ZONE + 1);
            int updated = executor.update(SQL_CAS, end, originZoneId, start);
            if (updated == 1) {
                return new long[]{start, end};
            }
        }
        throw new IllegalStateException("<ZoneUserSeqGenerator> 连续 " + MAX_CAS_ATTEMPTS
                + " 次号段条件更新失败：zoneId=" + originZoneId
                + "。正常并发下不会发生；先查是否有别的进程在疯狂抢号或号段表被手工改过");
    }

    /** 一个区号的内存号段：[{@code next}, {@code limit})。 */
    private static final class ZoneBucket {

        private final ReentrantLock lock = new ReentrantLock();

        private long next;

        private long limit;
    }
}
