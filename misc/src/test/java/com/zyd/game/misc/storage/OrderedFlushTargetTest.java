package com.zyd.game.misc.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.zyd.game.misc.writebehind.FlushTarget;

/**
 * {@link OrderedFlushTarget}：<b>按顺序刷、前一步失败则后面的不做、兜底按步骤号回放</b>。
 *
 * <p>顺序是正确性要求（快照先于日志），不是性能偏好。
 */
public class OrderedFlushTargetTest {

    @Test
    public void flushesInOrderAndStopsOnFailure() {
        List<String> log = new ArrayList<>();
        FakeStep first = new FakeStep("snapshot", log);
        FakeStep second = new FakeStep("command", log);
        FakeStep third = new FakeStep("ledger", log);
        first.pending = 1;
        second.pending = 1;
        third.pending = 1;
        second.failure = new RuntimeException("库不可用");

        OrderedFlushTarget target = new OrderedFlushTarget("item",
                List.of(first, second, third), 1_000L, 200L, 10_000L);
        try {
            target.flush();
            fail("步骤失败必须抛");
        } catch (OrderedFlushTarget.StepFailedException expected) {
            assertEquals("item", expected.module());
            assertEquals(1, expected.stepIndex());
        }
        assertEquals(List.of("snapshot", "command"), log);
        assertEquals("失败之后的步骤本轮不能做", 1, third.pending);
    }

    @Test
    public void pendingCountSumsSteps() {
        FakeStep first = new FakeStep("a", new ArrayList<>());
        FakeStep second = new FakeStep("b", new ArrayList<>());
        first.pending = 1;
        second.pending = 2;
        OrderedFlushTarget target = new OrderedFlushTarget("m", List.of(first, second),
                1_000L, 200L, 10_000L);
        assertEquals(3, target.pendingCount());
    }

    @Test
    public void snapshotTagsStepsAndRestoreRoutes() {
        FakeStep first = new FakeStep("a", new ArrayList<>());
        FakeStep second = new FakeStep("b", new ArrayList<>());
        first.pending = 1;
        second.pending = 1;
        OrderedFlushTarget target = new OrderedFlushTarget("m", List.of(first, second),
                1_000L, 200L, 10_000L);

        List<Map<String, Object>> snapshot = target.snapshotPending();
        assertEquals(2, snapshot.size());
        assertEquals(0, ((Number) snapshot.get(0).get("step")).intValue());
        assertEquals(1, ((Number) snapshot.get(1).get("step")).intValue());

        FakeStep restoredFirst = new FakeStep("a", new ArrayList<>());
        FakeStep restoredSecond = new FakeStep("b", new ArrayList<>());
        OrderedFlushTarget restored = new OrderedFlushTarget("m",
                List.of(restoredFirst, restoredSecond), 1_000L, 200L, 10_000L);
        assertEquals(2, restored.restorePending(snapshot));
        assertEquals(1, restoredFirst.pending);
        assertEquals(1, restoredSecond.pending);
    }

    @Test
    public void restoreRejectsUnknownStep() {
        FakeStep only = new FakeStep("a", new ArrayList<>());
        OrderedFlushTarget target = new OrderedFlushTarget("m", List.of(only),
                1_000L, 200L, 10_000L);
        try {
            target.restorePending(List.of(Map.of("step", 3, "x", 1)));
            fail("步骤号越界必须抛：可能是模块改了步骤顺序，需要人判断");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("超出范围"));
        }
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
        public List<Map<String, Object>> snapshotPending() {
            return pending == 0 ? List.of() : List.of(Map.of("name", name));
        }

        @Override
        public int restorePending(List<Map<String, Object>> entries) {
            pending += entries.size();
            return entries.size();
        }
    }
}
