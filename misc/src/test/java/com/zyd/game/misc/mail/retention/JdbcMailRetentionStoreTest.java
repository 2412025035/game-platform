package com.zyd.game.misc.mail.retention;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.mail.JdbcMailboxStore;
import com.zyd.game.misc.mail.Mail;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailDraft;
import com.zyd.game.misc.mail.MailTestDatabase;
import com.zyd.game.misc.mail.MailType;

/**
 * {@link JdbcMailRetentionStore} 的<b>真实库</b>用例：统计口径、扫描顺序、按批删除、
 * 以及「按 id 删除时 SQL 仍会再判一次到期条件」这条安全边界。
 *
 * <h2>这里最值钱的两条</h2>
 * <ul>
 *   <li><b>只删过保留期的行</b>：把「未到保留期」与「还没过期」的 id 混进删除列表，
 *       必须一行都不动 —— 否则归档与删除之间的一次并发改动就会删掉玩家还能领的邮件；</li>
 *   <li><b>脚本里确实有 {@code Idx_Expire}</b>：清理语句按 {@code ExpireAtMs} 过滤，
 *       没有这个索引时表一大每批都要扫全索引（{@code Idx_User_Expire} 的前缀是 UserId，用不上）。</li>
 * </ul>
 *
 * <h2>缺省跳过</h2>
 * 没给 {@code -Dplatform.db.properties}（仓库外的连接配置）时用 {@code Assume} 跳过；
 * 用例只碰自己建库里的行，不碰任何已有库。
 */
public class JdbcMailRetentionStoreTest {

    private static final String DB = "platform_test_mail";
    private static final long USER = 8001L;
    private static final long OTHER = 8002L;
    private static final long NOW = 1_700_000_000_000L;
    private static final long DAY = MailRetentionPolicy.DAY_MS;

    /** 过期 30 天以上才删。 */
    private static final long CUTOFF = NOW - 30 * DAY;

    private Jdbc jdbc;
    private JdbcMailboxStore mailbox;
    private JdbcMailRetentionStore store;

    private final AtomicLong ids = new AtomicLong(20_000L);

    @Before
    public void setUp() {
        jdbc = MailTestDatabase.open(DB);
        jdbc.update("DELETE FROM user_mail");
        mailbox = new JdbcMailboxStore(jdbc);
        store = new JdbcMailRetentionStore(jdbc);
    }

    @Test
    public void countsOnlyRowsExpiredBeforeCutoff() {
        long claimed = insert(USER, CUTOFF - DAY);
        long withdrawn = insert(OTHER, CUTOFF - 5 * DAY);
        long unclaimed = insert(USER, CUTOFF);
        insert(USER, CUTOFF + 1);
        insert(USER, NOW + DAY);

        assertTrue(mailbox.claim(claimed, USER, CUTOFF - DAY - 1));
        assertTrue(mailbox.withdraw(OTHER, withdrawn, CUTOFF - 5 * DAY - 1));

        RetentionCounts all = store.countEligible(CUTOFF, null);
        assertEquals("截止时刻上的行也算（<=）：3 条", 3, all.total());
        assertEquals(1, all.claimed());
        assertEquals(1, all.withdrawn());
        assertEquals(1, all.unclaimed());

        RetentionCounts onlyUser = store.countEligible(CUTOFF, USER);
        assertEquals(2, onlyUser.total());
        assertEquals(1, onlyUser.claimed());
        assertEquals(0, onlyUser.withdrawn());
        assertEquals(1, onlyUser.unclaimed());

        assertTrue(unclaimed > 0);
    }

    @Test
    public void scanReturnsEligibleInMailIdOrderAndRespectsLimitAndUser() {
        long first = insert(USER, CUTOFF - 3 * DAY);
        long second = insert(OTHER, CUTOFF - 2 * DAY);
        long third = insert(USER, CUTOFF - DAY);
        long live = insert(USER, NOW + DAY);

        List<Long> page = store.scanEligible(CUTOFF, null, 2).stream().map(m -> m.mailId()).toList();
        assertEquals("按 MailId 升序、最多 2 条", List.of(first, second), page);

        List<Long> allEligible = store.scanEligible(CUTOFF, null, 10).stream().map(m -> m.mailId()).toList();
        assertEquals(List.of(first, second, third), allEligible);
        assertFalse("未过期的不在候选里：" + allEligible, allEligible.contains(live));

        List<Long> userOnly = store.scanEligible(CUTOFF, USER, 10).stream().map(m -> m.mailId()).toList();
        assertEquals(List.of(first, third), userOnly);
    }

    @Test
    public void deleteBatchRemovesOnlyEligibleRows() {
        insert(USER, CUTOFF - 3 * DAY);
        insert(USER, CUTOFF - 2 * DAY);
        insert(OTHER, CUTOFF - DAY);
        insert(USER, CUTOFF + 1);
        insert(USER, NOW + DAY);

        assertEquals(2, store.deleteEligibleBatch(CUTOFF, null, 2));
        assertEquals(1, store.deleteEligibleBatch(CUTOFF, null, 2));
        assertEquals("没有候选后返回 0", 0, store.deleteEligibleBatch(CUTOFF, null, 2));
        assertEquals("只剩两封不该删的", 2, countRows());
    }

    @Test
    public void deleteByIdsRefusesRowsThatAreNotEligible() {
        long eligible = insert(USER, CUTOFF - DAY);
        long notOldEnough = insert(USER, CUTOFF + 1);

        List<Mail> candidates = List.of(
                mailbox.find(USER, eligible).orElseThrow(),
                mailbox.find(USER, notOldEnough).orElseThrow());
        int removed = store.deleteEligibleByMails(CUTOFF, candidates);

        assertEquals("只有满足到期条件的那条被删", 1, removed);
        assertTrue("过期的已删", mailbox.find(USER, eligible).isEmpty());
        assertTrue("未到保留期的一行都不能动", mailbox.find(USER, notOldEnough).isPresent());
        assertEquals("空列表直接返回 0", 0, store.deleteEligibleByMails(CUTOFF, List.of()));
    }

    @Test
    public void schemaScriptDeclaresExpireIndex() {
        // 库里可能早就有这张表（CREATE TABLE IF NOT EXISTS 不会补索引），
        // 所以先删表再按脚本重建 —— 验的是脚本，不是「库里碰巧有」。
        jdbc.update("DROP TABLE IF EXISTS user_mail");
        MailTestDatabase.recreateSchema(DB);

        List<Integer> found = jdbc.query(
                "SELECT COUNT(*) AS C FROM information_schema.statistics"
                        + " WHERE table_schema = DATABASE() AND table_name = 'user_mail'"
                        + " AND index_name = 'Idx_Expire'",
                rs -> rs.getInt("C"));
        assertEquals("建表脚本必须声明 Idx_Expire（清理按 ExpireAtMs 过滤）", 1, found.get(0).intValue());
    }

    @Test
    public void mainArchivesThenDeletesOnlyExpiredRows() throws Exception {
        insert(USER, CUTOFF - 3 * DAY);
        insert(USER, CUTOFF - 2 * DAY);
        insert(OTHER, CUTOFF - DAY);
        insert(USER, CUTOFF - 4 * DAY);
        long live = insert(USER, NOW + DAY);

        Path archiveDir = Files.createTempDirectory("mail-retention-");
        MailRetentionMain.Options options = MailRetentionMain.Options.parse(new String[]{
                "--db=unused.properties",
                "--older-than-days=30",
                "--limit=2",
                "--apply",
                "--archive-dir=" + archiveDir});
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = MailRetentionMain.execute(options, store, NOW,
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));

        assertEquals("执行失败：" + err.toString(StandardCharsets.UTF_8), 0, code);
        assertEquals("只剩未过期的那封", 1, countRows());
        assertTrue("未过期的必须还在", mailbox.find(USER, live).isPresent());

        List<Path> files;
        try (var stream = Files.list(archiveDir)) {
            files = stream.toList();
        }
        assertEquals(1, files.size());
        List<String> lines = Files.readAllLines(files.get(0), StandardCharsets.UTF_8);
        assertEquals("表头 + 4 封过期的", 5, lines.size());
    }

    // ---------------------------------------------------------------- 夹具

    private long insert(long userId, long expireAtMs) {
        long id = ids.incrementAndGet();
        mailbox.insert(new MailDraft(userId, MailType.COMPENSATION, "标题" + id, "正文",
                List.of(new MailAttachment("currency", 1, 1)), "ops", "GM_GRANT",
                expireAtMs - DAY, expireAtMs).withId(id));
        return id;
    }

    private int countRows() {
        return jdbc.query("SELECT COUNT(*) AS C FROM user_mail", rs -> rs.getInt("C")).get(0);
    }
}
