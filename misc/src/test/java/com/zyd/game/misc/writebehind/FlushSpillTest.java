package com.zyd.game.misc.writebehind;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * {@link FlushSpill} 的语义：<b>落盘完整 / 补写后删文件 / 有未知模块时不删 / 刷不成功时不删</b>。
 *
 * <h2>为什么「不删」的两条最要紧</h2>
 * 删早了就是<b>真丢数据</b>：模块被下线（文件里还有它的条目）、或库还没好（补写刷失败）。
 * 这两种情况下文件必须留着，让人决定怎么处理 —— 程序替人丢掉是唯一不可挽回的错误。
 */
public class FlushSpillTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    /** 待落库内容可注入的目标。 */
    private static final class FakeTarget implements FlushTarget {

        private final String name;

        private final List<Map<String, Object>> pending = new ArrayList<>();

        /** 最近一次 flush 写掉的内容（用例断言「补写真的走了刷库路径」）。 */
        private final List<Map<String, Object>> flushed = new ArrayList<>();

        private RuntimeException failure;

        private FakeTarget(String name) {
            this.name = name;
        }

        private FakeTarget add(int n) {
            for (int i = 0; i < n; i++) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("kind", "probe");
                entry.put("n", i);
                pending.add(entry);
            }
            return this;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public long defaultIntervalMs() {
            return 1_000L;
        }

        @Override
        public long minIntervalMs() {
            return 200L;
        }

        @Override
        public long maxIntervalMs() {
            return 10_000L;
        }

        @Override
        public int pendingCount() {
            return pending.size();
        }

        @Override
        public FlushOutcome flush() {
            if (failure != null) {
                throw failure;
            }
            int written = pending.size();
            flushed.clear();
            flushed.addAll(pending);
            pending.clear();
            return new FlushOutcome(written, "");
        }

        @Override
        public List<Map<String, Object>> snapshotPending() {
            return List.copyOf(pending);
        }

        @Override
        public int restorePending(List<Map<String, Object>> entries) {
            // 幂等：按 n 去重（与真实实现同一条要求 —— 文件可能被读两次）。
            int restored = 0;
            for (Map<String, Object> entry : entries) {
                boolean exists = pending.stream()
                        .anyMatch(existing -> existing.get("n").equals(entry.get("n")));
                if (!exists) {
                    pending.add(entry);
                    restored++;
                }
            }
            return restored;
        }
    }

    private FlushRegistry registry(FlushTarget... targets) {
        FlushRegistry registry = new FlushRegistry((table, key) -> Optional.empty());
        for (FlushTarget target : targets) {
            registry.register(target);
        }
        return registry;
    }

    @Test
    public void writeProducesOneLinePerEntryPlusMeta() throws IOException {
        FakeTarget item = new FakeTarget("item").add(2);
        FakeTarget mail = new FakeTarget("mail").add(1);
        Path file = folder.getRoot().toPath().resolve("spill/item-spill.jsonl");

        int written = FlushSpill.write(file, registry(item, mail));

        assertEquals(3, written);
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        assertEquals("1 行元信息 + 3 条内容", 4, lines.size());
        assertTrue(lines.get(0), lines.get(0).contains("\"t\":\"#meta\""));
        assertTrue(lines.get(1), lines.get(1).contains("\"t\":\"item\""));
        assertTrue("每条都要带模块名（补写时按名字找目标）", lines.get(3).contains("\"t\":\"mail\""));
        assertFalse("临时文件不能留下", Files.exists(file.resolveSibling("item-spill.jsonl.tmp")));
    }

    @Test
    public void emptyPendingWritesNothing() throws IOException {
        Path file = folder.getRoot().toPath().resolve("spill/item-spill.jsonl");

        assertEquals(0, FlushSpill.write(file, registry(new FakeTarget("item"))));
        assertFalse("没有待落库内容就不该留下文件（否则下次启动会白跑一次补写）", Files.exists(file));
    }

    @Test
    public void replayRestoresFlushesAndDeletes() throws IOException {
        FakeTarget item = new FakeTarget("item").add(3);
        Path file = folder.getRoot().toPath().resolve("spill/item-spill.jsonl");
        FlushSpill.write(file, registry(item));

        // 模拟重启：新的目标（待落库为空）+ 同一份文件。
        FakeTarget fresh = new FakeTarget("item");
        FlushSpill.ReplayResult result = FlushSpill.replay(file, registry(fresh));

        assertEquals(3, result.restored());
        assertTrue(result.deleted());
        assertEquals("补写要真的落库，而不是只放回内存", 0, fresh.pendingCount());
        assertFalse(Files.exists(file));
    }

    @Test
    public void replayKeepsFileWhenAModuleIsUnknown() throws IOException {
        Path file = folder.getRoot().toPath().resolve("spill/item-spill.jsonl");
        FlushSpill.write(file, registry(new FakeTarget("mail").add(2)));

        // 这次进程里没有 mail 模块（被下线了）：不能替人丢掉那两条。
        FlushSpill.ReplayResult result = FlushSpill.replay(file, registry(new FakeTarget("item")));

        assertEquals(0, result.restored());
        assertEquals(List.of("mail"), result.unknown());
        assertFalse(result.deleted());
        assertTrue("文件必须留着，让人决定怎么处理", Files.exists(file));
    }

    @Test
    public void replayKeepsFileWhenFlushStillFails() throws IOException {
        Path file = folder.getRoot().toPath().resolve("spill/item-spill.jsonl");
        FlushSpill.write(file, registry(new FakeTarget("item").add(2)));

        FakeTarget fresh = new FakeTarget("item");
        fresh.failure = new IllegalStateException("库还是不可用");
        FlushSpill.ReplayResult result = FlushSpill.replay(file, registry(fresh));

        assertEquals(2, result.restored());
        assertEquals(1, result.failed().size());
        assertFalse(result.deleted());
        assertTrue(Files.exists(file));
    }

    @Test
    public void replayWithoutFileIsANoOp() throws IOException {
        FlushSpill.ReplayResult result = FlushSpill.replay(
                folder.getRoot().toPath().resolve("nope.jsonl"), registry(new FakeTarget("item")));

        assertEquals(0, result.restored());
        assertFalse(result.deleted());
        assertTrue(result.detail(), result.detail().contains("没有兜底文件"));
    }

    @Test
    public void numbersSurviveTheRoundTrip() throws IOException {
        FakeTarget item = new FakeTarget("item");
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("kind", "balance");
        entry.put("userId", 7L);
        entry.put("defineId", 1101001);
        entry.put("delta", -20L);
        item.pending.add(entry);
        Path file = folder.getRoot().toPath().resolve("spill/item-spill.jsonl");
        FlushSpill.write(file, registry(item));

        FakeTarget fresh = new FakeTarget("item");
        FlushSpill.replay(file, registry(fresh));

        // gson 反序列化到 Map<String,Object> 会把数字变成 Double，所以实现必须用 Number 取值 ——
        // 这条用例就是那个约定的守卫。注意补写会立刻刷库，所以要断言「刷掉的那一份」。
        Map<String, Object> restored = fresh.flushed.get(0);
        assertEquals(7L, ((Number) restored.get("userId")).longValue());
        assertEquals(1101001, ((Number) restored.get("defineId")).intValue());
        assertEquals(-20L, ((Number) restored.get("delta")).longValue());
    }
}
