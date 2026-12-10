package com.zyd.game.gameserver.id;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.zyd.game.gameserver.zone.config.ZoneUserIdCodec;
import com.zyd.game.jdbc.RowMapper;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * {@link ZoneUserSeqGenerator} 的号段分配（纯逻辑：内存假 {@link SqlExecutor}，不连库）。
 *
 * <h2>为什么值得单独测</h2>
 * 发号器错了只有两种表现，且都不会抛异常：
 * <ul>
 *   <li><b>重复发号</b>：两个玩家拿到同一个 id（并发/多进程时条件更新写错）——
 *       表现是「后登录的人把前一个人的数据覆盖了」；</li>
 *   <li><b>号段用尽后静默进位</b>：一个区的号跑到下一个区的号段里，两个区数据混在一起。</li>
 * </ul>
 * 三条不变量：每段只在条件更新成功时前进、并发下号唯一、越界抛异常。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code reserveSegment} 里的条件更新换成无条件 {@code UPDATE ... SET next_seq = ?}（丢掉
 * {@code AND next_seq = ?}）→ {@link #casConflictIsRetriedInsteadOfDuplicatingNumbers()} 红
 * （假执行器注入的 CAS 冲突不再触发重试，号段被「抢走」却仍按旧值发号）。
 */
public class ZoneUserSeqGeneratorTest {

    @Test
    public void allocatesInBatchesAndHandsOutEveryNumberExactlyOnce() {
        InMemorySeqExecutor executor = new InMemorySeqExecutor();
        ZoneUserSeqGenerator generator = new ZoneUserSeqGenerator(executor, 10);

        List<Long> seqs = new ArrayList<Long>();
        for (int i = 0; i < 25; i++) {
            seqs.add(generator.nextSeq(7));
        }

        assertEquals("按 step=10 批发 25 个号 → 3 次条件更新", 3, executor.casCount.get());
        assertEquals(new TreeSet<Long>(range(1, 25)), new TreeSet<Long>(seqs));
    }

    @Test
    public void nextUserIdEncodesTheZonePrefix() {
        ZoneUserSeqGenerator generator = new ZoneUserSeqGenerator(new InMemorySeqExecutor(), 10);

        long first = generator.nextUserId(7);
        long second = generator.nextUserId(7);

        assertEquals("7 服第 1 号", 70_000_001L, first);
        assertEquals(70_000_002L, second);
        assertEquals(7, ZoneUserIdCodec.originZoneIdOf(first));
        assertEquals(1L, ZoneUserIdCodec.seqOf(first));
    }

    @Test
    public void casConflictIsRetriedInsteadOfDuplicatingNumbers() {
        InMemorySeqExecutor executor = new InMemorySeqExecutor();
        executor.failNextCasUpdates.set(2);
        ZoneUserSeqGenerator generator = new ZoneUserSeqGenerator(executor, 10);

        long seq = generator.nextSeq(7);

        assertEquals("冲突后重读重试，仍从 1 开始", 1L, seq);
        assertEquals("两次冲突 + 一次成功", 3, executor.casCount.get());
        assertEquals("号段表只前进了一段", 11L, executor.nextSeqOf(7).longValue());
    }

    @Test
    public void exhaustedCasIsLoud() {
        InMemorySeqExecutor executor = new InMemorySeqExecutor();
        executor.alwaysFailCas = true;
        ZoneUserSeqGenerator generator = new ZoneUserSeqGenerator(executor, 10);

        try {
            generator.nextSeq(7);
            fail("连续 CAS 失败必须抛，不能一直转");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("zoneId=7"));
        }
    }

    @Test
    public void overflowIsRejectedInsteadOfBleedingIntoTheNextZone() {
        InMemorySeqExecutor executor = new InMemorySeqExecutor();
        long almostFull = ZoneUserIdCodec.MAX_SEQ_PER_ZONE - 4L;
        executor.seed(7, almostFull);
        ZoneUserSeqGenerator generator = new ZoneUserSeqGenerator(executor, 10);

        for (long expected = almostFull; expected <= ZoneUserIdCodec.MAX_SEQ_PER_ZONE; expected++) {
            assertEquals(expected, generator.nextSeq(7));
        }
        try {
            generator.nextSeq(7);
            fail("号段用尽必须抛，绝不能进位到下一个区号的号段");
        } catch (IllegalStateException expected) {
            assertTrue("消息要指明区号：" + expected.getMessage(), expected.getMessage().contains("zoneId=7"));
            assertTrue(expected.getMessage().contains("已用尽"));
        }
        assertEquals("号段表停在 MAX+1，不回绕", ZoneUserIdCodec.MAX_SEQ_PER_ZONE + 1L,
                executor.nextSeqOf(7).longValue());
    }

    @Test
    public void concurrentAllocationProducesUniqueMonotonicNumbers() throws Exception {
        final int threadCount = 8;
        final int perThread = 200;
        final InMemorySeqExecutor executor = new InMemorySeqExecutor();
        final ZoneUserSeqGenerator generator = new ZoneUserSeqGenerator(executor, 10);

        final Set<Long> collected = Collections.synchronizedSet(new HashSet<Long>());
        final AtomicInteger failures = new AtomicInteger();
        CountDownLatch startGate = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<Thread>(threadCount);
        for (int t = 0; t < threadCount; t++) {
            Thread thread = new Thread(() -> {
                try {
                    startGate.await();
                    long previous = 0;
                    for (int i = 0; i < perThread; i++) {
                        long seq = generator.nextSeq(7);
                        if (seq <= previous) {
                            failures.incrementAndGet();
                        }
                        previous = seq;
                        if (!collected.add(seq)) {
                            failures.incrementAndGet();
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (RuntimeException e) {
                    failures.incrementAndGet();
                }
            }, "seq-" + t);
            threads.add(thread);
            thread.start();
        }
        startGate.countDown();
        for (Thread thread : threads) {
            thread.join(30_000L);
            assertFalse("发号线程必须在超时内结束", thread.isAlive());
        }

        assertEquals("不能重复发号、不能报错", 0, failures.get());
        assertEquals(threadCount * perThread, collected.size());
        assertEquals("序号集合就是 1..N", new TreeSet<Long>(range(1, threadCount * perThread)),
                new TreeSet<Long>(collected));
    }

    @Test
    public void invalidZoneIdIsRejectedBeforeTouchingTheDatabase() {
        InMemorySeqExecutor executor = new InMemorySeqExecutor();
        ZoneUserSeqGenerator generator = new ZoneUserSeqGenerator(executor, 10);

        try {
            generator.nextSeq(0);
            fail("区号 0 必须抛");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("originZoneId=0"));
        }
        assertEquals("非法区号不应产生任何 SQL", 0, executor.casCount.get());
    }

    private static List<Long> range(long fromInclusive, long toInclusive) {
        List<Long> result = new ArrayList<Long>();
        for (long value = fromInclusive; value <= toInclusive; value++) {
            result.add(value);
        }
        return result;
    }

    /** 内存号段表：只认发号器用的三条 SQL。 */
    private static final class InMemorySeqExecutor implements SqlExecutor {

        private final ConcurrentHashMap<Integer, Long> rows = new ConcurrentHashMap<Integer, Long>();

        private final AtomicInteger casCount = new AtomicInteger();

        private final AtomicInteger failNextCasUpdates = new AtomicInteger();

        private volatile boolean alwaysFailCas;

        private void seed(int zoneId, long nextSeq) {
            rows.put(Integer.valueOf(zoneId), Long.valueOf(nextSeq));
        }

        private Long nextSeqOf(int zoneId) {
            return rows.get(Integer.valueOf(zoneId));
        }

        @Override
        public int update(String sql, Object... args) {
            if (sql.startsWith("INSERT IGNORE")) {
                rows.putIfAbsent((Integer) args[0], Long.valueOf(1L));
                return 1;
            }
            if (sql.startsWith("UPDATE zone_user_seq")) {
                casCount.incrementAndGet();
                if (alwaysFailCas || consumeInjectedFailure()) {
                    return 0;
                }
                Long next = (Long) args[0];
                Integer zoneId = (Integer) args[1];
                Long expected = (Long) args[2];
                return rows.replace(zoneId, expected, next) ? 1 : 0;
            }
            throw new UnsupportedOperationException("未预期的 SQL：" + sql);
        }

        private boolean consumeInjectedFailure() {
            int remaining = failNextCasUpdates.get();
            while (remaining > 0) {
                if (failNextCasUpdates.compareAndSet(remaining, remaining - 1)) {
                    return true;
                }
                remaining = failNextCasUpdates.get();
            }
            return false;
        }

        @Override
        public OptionalLong queryLong(String sql, Object... args) {
            if (sql.startsWith("SELECT next_seq")) {
                Long value = rows.get((Integer) args[0]);
                return value == null ? OptionalLong.empty() : OptionalLong.of(value.longValue());
            }
            throw new UnsupportedOperationException("未预期的 SQL：" + sql);
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            throw new UnsupportedOperationException("用例不使用：" + sql);
        }

        @Override
        public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... args) {
            throw new UnsupportedOperationException("用例不使用：" + sql);
        }

        @Override
        public Optional<String> queryString(String sql, Object... args) {
            throw new UnsupportedOperationException("用例不使用：" + sql);
        }

        @Override
        public int[] batch(String sql, List<Object[]> batchArgs) {
            throw new UnsupportedOperationException("用例不使用：" + sql);
        }
    }
}
