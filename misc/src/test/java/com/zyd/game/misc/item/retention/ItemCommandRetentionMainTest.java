package com.zyd.game.misc.item.retention;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * {@link ItemCommandRetentionMain} 的参数边界与执行流程（仓储用替身，不连库）。
 *
 * <h2>这里最值钱的三条</h2>
 * <ul>
 *   <li><b>缺省不删</b>：不带 {@code --apply} 时不得调用任何删除方法；</li>
 *   <li><b>归档先于删除</b>：{@code --archive-dir} 模式下，删除的命令 id 必须都已经写进文件；</li>
 *   <li><b>参数错误退出码 2</b>：保留 0 天、归档目录却没 {@code --apply} 这类组合必须在连库之前被拒。</li>
 * </ul>
 */
public class ItemCommandRetentionMainTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static final long NOW = 1_700_000_000_000L;

    private static final long DAY = ItemCommandRetentionPolicy.DAY_MS;

    @Test
    public void missingDbIsRejectedBeforeConnecting() {
        Result result = runMain("--older-than-days=30");
        assertEquals(2, result.code);
        assertTrue(result.err.contains("--db"));
    }

    @Test
    public void missingRetentionDaysIsRejected() {
        Result result = runMain("--db=x.properties");
        assertEquals(2, result.code);
        assertTrue(result.err.contains("--older-than-days"));
    }

    @Test
    public void zeroRetentionDaysIsRejected() {
        Result result = runMain("--db=x.properties", "--older-than-days=0");
        assertEquals(2, result.code);
        assertTrue("要说明为什么不能是 0：" + result.err, result.err.contains(">= 1"));
    }

    @Test
    public void archiveWithoutApplyIsRejected() {
        Result result = runMain("--db=x.properties", "--older-than-days=30",
                "--archive-dir=" + temp.getRoot().toPath());
        assertEquals(2, result.code);
        assertTrue(result.err.contains("--archive-dir"));
    }

    @Test
    public void unknownArgumentIsRejected() {
        Result result = runMain("--db=x.properties", "--older-than-days=30", "--delete-all=true");
        assertEquals(2, result.code);
        assertTrue(result.err.contains("--delete-all"));
    }

    @Test
    public void dryRunNeverDeletes() {
        FakeStore store = new FakeStore(rows(5));
        Result result = execute(store, "--db=x.properties", "--older-than-days=30");

        assertEquals(0, result.code);
        assertTrue("要打印候选数：" + result.out, result.out.contains("候选：5 条"));
        assertTrue(result.out.contains("dry-run"));
        assertFalse("dry-run 不许调用删除", store.deleteCalled());
    }

    @Test
    public void applyWithoutArchiveDeletesInBatches() {
        FakeStore store = new FakeStore(rows(5));
        Result result = execute(store, "--db=x.properties", "--older-than-days=30",
                "--limit=2", "--apply");

        assertEquals(0, result.code);
        assertEquals("5 条都要删掉", 5, store.deletedIds.size());
        assertEquals("5 条按每批 2 条：2+2+1 = 3 批", 3, store.batchDeletes);
        assertTrue(result.out.contains("已删除 5 条"));
    }

    @Test
    public void applyWithArchiveWritesFileThenDeletesTheSameIds() throws Exception {
        FakeStore store = new FakeStore(rows(5));
        Path archiveDir = temp.newFolder("archive").toPath();
        Result result = execute(store, "--db=x.properties", "--older-than-days=30",
                "--limit=2", "--apply", "--archive-dir=" + archiveDir);

        assertEquals(0, result.code);
        assertEquals(5, store.deletedIds.size());
        List<Path> files;
        try (var stream = Files.list(archiveDir)) {
            files = stream.toList();
        }
        assertEquals("只应有一个归档文件", 1, files.size());
        List<String> lines = Files.readAllLines(files.get(0), StandardCharsets.UTF_8);
        assertEquals("表头 + 5 行", 6, lines.size());
        for (int i = 1; i < lines.size(); i++) {
            String archivedId = lines.get(i).split("\t", -1)[0];
            assertTrue("归档里出现的每一行都必须被删掉：" + archivedId,
                    store.deletedIds.contains(archivedId));
        }
    }

    @Test
    public void cutoffIsNowMinusRetentionDays() {
        ItemCommandRetentionPolicy policy = new ItemCommandRetentionPolicy(30, 100);
        assertEquals(NOW - 30 * DAY, policy.cutoffMs(NOW));
        try {
            new ItemCommandRetentionPolicy(0, 100);
            fail("0 天必须被拒");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains(">= 1"));
        }
    }

    private Result runMain(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = ItemCommandRetentionMain.run(args, NOW,
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Result(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private Result execute(FakeStore store, String... args) {
        ItemCommandRetentionMain.Options options = ItemCommandRetentionMain.Options.parse(args);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = ItemCommandRetentionMain.execute(options, store, NOW,
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Result(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private static List<ItemCommandRetentionStore.Row> rows(int count) {
        List<ItemCommandRetentionStore.Row> rows = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            rows.add(new ItemCommandRetentionStore.Row("cmd-" + i, 7001L, "d".repeat(64),
                    "SUCCESS", NOW - 40L * DAY));
        }
        return rows;
    }

    private record Result(int code, String out, String err) {
    }

    /** 替身仓储：只做内存增删，用来观察「调用了哪些删除方法」。 */
    private static final class FakeStore implements ItemCommandRetentionStore {

        private final List<Row> eligible;

        private final List<String> deletedIds = new ArrayList<>();

        private int batchDeletes;

        FakeStore(List<Row> eligible) {
            this.eligible = new ArrayList<>(eligible);
        }

        boolean deleteCalled() {
            return batchDeletes > 0 || !deletedIds.isEmpty();
        }

        @Override
        public long countEligible(long cutoffMs, Long userId) {
            return eligible.stream().filter(r -> r.createdAtMs() <= cutoffMs).count();
        }

        @Override
        public List<Row> scanEligible(long cutoffMs, Long userId, int limit) {
            return eligible.stream().filter(r -> r.createdAtMs() <= cutoffMs)
                    .limit(limit).toList();
        }

        @Override
        public int deleteEligibleByCommandIds(long cutoffMs, List<String> commandIds) {
            int removed = 0;
            for (String id : commandIds) {
                boolean hit = eligible.removeIf(r -> r.commandId().equals(id) && r.createdAtMs() <= cutoffMs);
                if (hit) {
                    deletedIds.add(id);
                    removed++;
                }
            }
            return removed;
        }

        @Override
        public int deleteEligibleBatch(long cutoffMs, Long userId, int limit) {
            batchDeletes++;
            int removed = 0;
            while (removed < limit && !eligible.isEmpty()) {
                Row row = eligible.remove(0);
                if (row.createdAtMs() <= cutoffMs) {
                    deletedIds.add(row.commandId());
                    removed++;
                }
            }
            return removed;
        }
    }
}
