package com.zyd.game.misc.mail.retention;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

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

import com.zyd.game.misc.mail.Mail;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailDraft;
import com.zyd.game.misc.mail.MailType;

/**
 * {@link MailRetentionMain} 的参数边界与执行流程（仓储用替身，不连库）。
 *
 * <h2>这里最值钱的三条</h2>
 * <ul>
 *   <li><b>缺省不删</b>：不带 {@code --apply} 时不得调用任何删除方法 —— 这是「误跑一次」与
 *       「数据没了」之间的唯一防线；</li>
 *   <li><b>归档先于删除</b>：{@code --archive-dir} 模式下，删除的 id 必须都已经写进文件；</li>
 *   <li><b>参数错误退出码 2</b>：保留 0 天、归档目录却没 {@code --apply} 这类组合必须在
 *       连库之前就被拒。</li>
 * </ul>
 */
public class MailRetentionMainTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static final long NOW = 1_700_000_000_000L;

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
        FakeStore store = new FakeStore(mails(5));
        Result result = execute(store, "--db=x.properties", "--older-than-days=30");

        assertEquals(0, result.code);
        assertTrue("要打印候选数与状态拆分：" + result.out, result.out.contains("候选：5 封"));
        assertTrue(result.out.contains("dry-run"));
        assertFalse("dry-run 不许调用删除", store.deleteCalled());
    }

    @Test
    public void applyWithoutArchiveDeletesInBatches() {
        FakeStore store = new FakeStore(mails(5));
        Result result = execute(store, "--db=x.properties", "--older-than-days=30",
                "--limit=2", "--apply");

        assertEquals(0, result.code);
        assertEquals("5 封都要删掉", 5, store.deletedIds.size());
        assertEquals("5 封按每批 2 条：2+2+1 = 3 批", 3, store.batchDeletes);
        assertTrue(result.out.contains("已删除 5 封"));
    }

    @Test
    public void applyWithArchiveWritesFileThenDeletesTheSameIds() throws Exception {
        FakeStore store = new FakeStore(mails(5));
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
            long archivedId = Long.parseLong(lines.get(i).split("\t", -1)[0]);
            assertTrue("归档里出现的每一行都必须被删掉：" + archivedId,
                    store.deletedIds.contains(archivedId));
        }
    }

    @Test
    public void storeFailureReturnsTwoAndNamesTheReason() {
        FakeStore store = new FakeStore(mails(1));
        store.failure = new IllegalStateException("连接断了");
        Result result = execute(store, "--db=x.properties", "--older-than-days=30", "--apply");

        assertEquals(2, result.code);
        assertTrue(result.err.contains("连接断了"));
    }

    private Result runMain(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = MailRetentionMain.run(args, NOW,
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Result(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private Result execute(FakeStore store, String... args) {
        MailRetentionMain.Options options = MailRetentionMain.Options.parse(args);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = MailRetentionMain.execute(options, store, NOW,
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Result(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private static List<Mail> mails(int count) {
        List<Mail> mails = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            long id = 1_000L + i;
            mails.add(new MailDraft(7001L, MailType.COMPENSATION, "标题" + i, "正文",
                    List.of(new MailAttachment("currency", 1, 10)), "ops", "GM_GRANT",
                    NOW - 40L * MailRetentionPolicy.DAY_MS, NOW - 10L * MailRetentionPolicy.DAY_MS)
                    .withId(id));
        }
        return mails;
    }

    private record Result(int code, String out, String err) {
    }

    /** 替身仓储：只做内存增删，用来观察「调用了哪些删除方法」。 */
    private static final class FakeStore implements MailRetentionStore {

        private final List<Mail> eligible;

        private final List<Long> deletedIds = new ArrayList<>();

        private int batchDeletes;

        private RuntimeException failure;

        FakeStore(List<Mail> eligible) {
            this.eligible = new ArrayList<>(eligible);
        }

        boolean deleteCalled() {
            return !deletedIds.isEmpty() || batchDeletes > 0;
        }

        @Override
        public RetentionCounts countEligible(long cutoffMs, Long userId) {
            failIfNeeded();
            long claimed = eligible.stream().filter(Mail::claimed).count();
            long withdrawn = eligible.stream().filter(Mail::withdrawn).count();
            long unclaimed = eligible.size() - claimed - withdrawn;
            return new RetentionCounts(eligible.size(), claimed, withdrawn, unclaimed);
        }

        @Override
        public List<Mail> scanEligible(long cutoffMs, Long userId, int limit) {
            failIfNeeded();
            return new ArrayList<>(eligible.subList(0, Math.min(limit, eligible.size())));
        }

        @Override
        public int deleteEligibleByMails(long cutoffMs, List<Mail> mails) {
            failIfNeeded();
            for (Mail mail : mails) {
                deletedIds.add(mail.mailId());
            }
            eligible.removeIf(mail -> mails.stream()
                    .anyMatch(m -> m.userId() == mail.userId() && m.mailId() == mail.mailId()));
            return mails.size();
        }

        @Override
        public int deleteEligibleBatch(long cutoffMs, Long userId, int limit) {
            failIfNeeded();
            int n = Math.min(limit, eligible.size());
            for (int i = 0; i < n; i++) {
                deletedIds.add(eligible.remove(0).mailId());
            }
            batchDeletes++;
            return n;
        }

        private void failIfNeeded() {
            if (failure != null) {
                throw failure;
            }
        }
    }
}
