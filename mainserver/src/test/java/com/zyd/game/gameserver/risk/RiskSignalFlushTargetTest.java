package com.zyd.game.gameserver.risk;

import static org.junit.Assert.assertEquals;

import java.util.List;
import java.util.Map;

import org.junit.Test;

/**
 * 信号刷库目标：模块名与间隔边界固定、步骤失败时条目留在日志里。
 *
 * <p>间隔上限同时是「崩溃最多丢多久」，所以它必须是一个明确的数，而不是「随便配」。
 */
public class RiskSignalFlushTargetTest {

    /** 一个可失败的假步骤：第一次抛，之后成功。 */
    private static final class FlakyStep implements com.zyd.game.misc.storage.FlushStep {
        private int pending = 3;
        private boolean failNext = true;

        @Override
        public int pendingCount() {
            return pending;
        }

        @Override
        public com.zyd.game.misc.writebehind.FlushTarget.FlushOutcome flush() {
            if (failNext) {
                failNext = false;
                throw new IllegalStateException("db down");
            }
            int written = pending;
            pending = 0;
            return new com.zyd.game.misc.writebehind.FlushTarget.FlushOutcome(written, "test");
        }

        @Override
        public List<Map<String, Object>> snapshotPending() {
            return pending == 0 ? List.of() : List.of(Map.of("n", pending));
        }

        @Override
        public int restorePending(List<Map<String, Object>> entries) {
            pending += entries.size();
            return entries.size();
        }
    }

    @Test
    public void nameAndBoundsAreStable() {
        RiskSignalFlushTarget target = new RiskSignalFlushTarget(new FlakyStep());
        assertEquals("risksignal", target.name());
        assertEquals(5_000L, target.defaultIntervalMs());
        assertEquals(1_000L, target.minIntervalMs());
        assertEquals(30_000L, target.maxIntervalMs());
    }

    @Test
    public void failedStepKeepsEntriesForRetry() {
        FlakyStep step = new FlakyStep();
        RiskSignalFlushTarget target = new RiskSignalFlushTarget(step);
        try {
            target.flush();
        } catch (RuntimeException expected) {
            // 第一步失败：接口约定是条目留在步骤自己手里。
        }
        assertEquals("失败不能丢条目", 3, target.pendingCount());
        assertEquals(3, target.flush().written());
        assertEquals(0, target.pendingCount());
    }

    @Test
    public void snapshotIsReplayable() {
        FlakyStep step = new FlakyStep();
        RiskSignalFlushTarget target = new RiskSignalFlushTarget(step);
        List<Map<String, Object>> snapshot = target.snapshotPending();
        assertEquals(1, snapshot.size());
        assertEquals("一份快照放回一个条目", 1, target.restorePending(snapshot));
        assertEquals("原有 3 条 + 放回 1 条", 4, target.pendingCount());
    }
}
