package com.zyd.game.gameserver.risk.retention;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/** 清理 CLI：dry-run 不删、apply 分批删到空、参数校验。 */
public class RiskSignalRetentionMainTest {

    private static final long NOW = 100 * RiskSignalRetentionPolicy.DAY_MS;

    /** 替身仓储：内存里维护一批「行」，删除时只删 ServerTsMs <= cutoff 的。 */
    private static final class FakeStore implements RiskSignalRetentionStore {

        private final List<Long> rows = new ArrayList<>();

        private int deleteCalls;

        @Override
        public long countEligible(long cutoffMs) {
            return rows.stream().filter(ts -> ts <= cutoffMs).count();
        }

        @Override
        public int deleteEligibleBatch(long cutoffMs, int limit) {
            deleteCalls++;
            int deleted = 0;
            var iterator = rows.iterator();
            while (iterator.hasNext() && deleted < limit) {
                if (iterator.next() <= cutoffMs) {
                    iterator.remove();
                    deleted++;
                }
            }
            return deleted;
        }
    }

    private static FakeStore store(int oldRows, int freshRows) {
        FakeStore store = new FakeStore();
        long cutoff = NOW - 30 * RiskSignalRetentionPolicy.DAY_MS;
        for (int i = 0; i < oldRows; i++) {
            store.rows.add(cutoff - 1);
        }
        for (int i = 0; i < freshRows; i++) {
            store.rows.add(cutoff + 1);
        }
        return store;
    }

    private static PrintStream sink(ByteArrayOutputStream buffer) {
        return new PrintStream(buffer, true, StandardCharsets.UTF_8);
    }

    @Test
    public void dryRunCountsWithoutDeleting() {
        FakeStore store = store(5, 3);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int code = RiskSignalRetentionMain.execute(
                options(false), store, NOW, sink(out), sink(new ByteArrayOutputStream()));
        assertEquals(0, code);
        assertEquals("dry-run 不删", 0, store.deleteCalls);
        assertEquals(8, store.rows.size());
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("候选：5 行"));
    }

    @Test
    public void applyDeletesOnlyExpiredRowsInBatches() {
        FakeStore store = store(5, 3);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int code = RiskSignalRetentionMain.execute(
                options(true), store, NOW, sink(out), sink(new ByteArrayOutputStream()));
        assertEquals(0, code);
        assertEquals("只剩未过期的 3 行", 3, store.rows.size());
        assertTrue("每批 2 条，5 行需要 3 次调用（2+2+1）", store.deleteCalls >= 3);
    }

    @Test
    public void unknownArgumentIsRejected() {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = RiskSignalRetentionMain.run(new String[]{"--db=x", "--older-than-days=1", "--bogus=1"},
                NOW, sink(new ByteArrayOutputStream()), sink(err));
        assertEquals(2, code);
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("不认识的参数"));
    }

    @Test
    public void missingDbIsRejected() {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = RiskSignalRetentionMain.run(new String[]{"--older-than-days=1"},
                NOW, sink(new ByteArrayOutputStream()), sink(err));
        assertEquals(2, code);
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("--db"));
    }

    private static RiskSignalRetentionMain.Options options(boolean apply) {
        return new RiskSignalRetentionMain.Options("unused.properties",
                new RiskSignalRetentionPolicy(30, 2), apply, null);
    }
}
