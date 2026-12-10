package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;

import org.junit.Test;

import com.zyd.game.misc.storage.FlushStep;
import com.zyd.game.misc.writebehind.FlushTarget;

/**
 * {@link ItemFlushTarget}：<b>三个步骤按「快照 → 命令记录 → 流水」的顺序刷，前一步失败后面不做</b>。
 *
 * <p>顺序是正确性要求，不是性能偏好：命令记录早于余额落库的崩溃窗口是「重试被判重挡下、
 * 而余额还没写」—— 静默少发。顺序只由组合根传参表达，所以这里钉住「按传入顺序执行」。
 */
public class ItemFlushTargetTest {

    @Test
    public void flushesStepsInGivenOrder() {
        List<String> log = new java.util.ArrayList<>();
        FakeStep snapshot = new FakeStep("snapshot", log);
        FakeStep command = new FakeStep("command", log);
        FakeStep ledger = new FakeStep("ledger", log);
        snapshot.pending = 1;
        command.pending = 1;
        ledger.pending = 1;

        ItemFlushTarget target = new ItemFlushTarget(snapshot, command, ledger);
        assertEquals("item", target.name());
        assertEquals(ItemFlushTarget.DEFAULT_INTERVAL_MS, target.defaultIntervalMs());
        assertEquals(ItemFlushTarget.MIN_INTERVAL_MS, target.minIntervalMs());
        assertEquals(ItemFlushTarget.MAX_INTERVAL_MS, target.maxIntervalMs());
        assertEquals(3, target.pendingCount());

        target.flush();
        assertEquals(List.of("snapshot", "command", "ledger"), log);
    }

    @Test
    public void snapshotFailureStopsLaterSteps() {
        List<String> log = new java.util.ArrayList<>();
        FakeStep snapshot = new FakeStep("snapshot", log);
        FakeStep command = new FakeStep("command", log);
        FakeStep ledger = new FakeStep("ledger", log);
        snapshot.pending = 1;
        snapshot.failure = new RuntimeException("库不可用");
        command.pending = 1;
        ledger.pending = 1;

        try {
            new ItemFlushTarget(snapshot, command, ledger).flush();
            fail("快照失败必须抛");
        } catch (RuntimeException expected) {
            assertTrue(expected.getMessage().contains("第 0 步"));
        }
        assertEquals("余额没落库时不能写命令记录/流水", List.of("snapshot"), log);
    }

    private static final class FakeStep implements FlushStep {

        private final String name;

        private final List<String> log;

        private int pending;

        private RuntimeException failure;

        private FakeStep(String name, List<String> log) {
            this.name = name;
            this.log = log;
        }

        @Override
        public int pendingCount() {
            return pending;
        }

        @Override
        public FlushTarget.FlushOutcome flush() {
            log.add(name);
            if (failure != null) {
                throw failure;
            }
            int written = pending;
            pending = 0;
            return new FlushTarget.FlushOutcome(written, name);
        }

        @Override
        public List<java.util.Map<String, Object>> snapshotPending() {
            return pending == 0 ? List.of() : List.of(java.util.Map.of("name", name));
        }

        @Override
        public int restorePending(List<java.util.Map<String, Object>> entries) {
            pending += entries.size();
            return entries.size();
        }
    }
}
