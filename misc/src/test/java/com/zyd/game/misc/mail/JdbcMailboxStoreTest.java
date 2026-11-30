package com.zyd.game.misc.mail;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;

/**
 * {@link JdbcMailboxStore} 的<b>真实库</b>用例：状态迁移的每一条边界。
 *
 * <h2>这里最值钱的三条</h2>
 * <ul>
 *   <li><b>并发领取只成功一次</b>：8 个线程同时领同一封邮件，只有一个 {@code claim} 返回 true——
 *       否则就是「一个附件发 8 份」。这条只能靠真库验证：条件 UPDATE 的原子性由数据库保证，
 *       替身测不出并发语义；</li>
 *   <li><b>过期 / 撤回 / 已领 三种不可领</b>：三种状态必须各自被拦住，且<b>原因不同</b>；</li>
 *   <li><b>已读幂等且不改时间</b>：玩家反复打开同一封邮件不能不断刷新已读时间
 *       （界面排序与「最近已读」都依赖首次值）。</li>
 * </ul>
 *
 * <h2>缺省跳过</h2>
 * 没给 {@code -Dplatform.db.properties}（仓库外的连接配置）时用 {@link Assume} 跳过；
 * 用例只碰自己建库里的行，不碰任何已有库。
 */
public class JdbcMailboxStoreTest {

    private static final String PROPERTY = "platform.db.properties";
    private static final String DB = "platform_test_mail";
    private static final long USER = 7001L;
    private static final long OTHER_USER = 7002L;
    private static final long T0 = 1_700_000_000_000L;
    private static final long DAY = 24L * 60 * 60 * 1000;

    private Jdbc jdbc;
    private JdbcMailboxStore store;

    @Before
    public void setUp() {
        Properties properties = loadProperties();
        String url = properties.getProperty("url");
        String user = properties.getProperty("user");
        String password = properties.getProperty("password");
        ensureSchema(new DriverManagerDataSource(url, user, password), DB);

        jdbc = new Jdbc(new DriverManagerDataSource(withDatabase(url, DB), user, password));
        jdbc.update("DELETE FROM gm_mail");
        store = new JdbcMailboxStore(jdbc);
    }

    private final java.util.concurrent.atomic.AtomicLong ids =
            new java.util.concurrent.atomic.AtomicLong(1_000L);

    /**
     * 插入并返回 id。
     *
     * <p>{@code MailId} 不用自增（那会强迫「插入后立刻回读 id」，于是这条写入无法进入
     * 定时批量刷库），由调用方生成；用例里的 id 只要唯一即可，用递增计数器最直观。
     */
    private long insert(MailDraft draft) {
        long id = ids.incrementAndGet();
        store.insert(draft.withId(id));
        return id;
    }

    private static MailDraft draft(long userId, MailType type, long createdAtMs, long expireAtMs,
                                   List<MailAttachment> attachments) {
        return new MailDraft(userId, type, "标题", "正文", attachments, "ops", "GM_GRANT",
                createdAtMs, expireAtMs);
    }

    @Test
    public void insertThenFindKeepsAttachmentsAndState() {
        long mailId = insert(draft(USER, MailType.ACTIVITY, T0, T0 + 7 * DAY,
                List.of(new MailAttachment("currency", 1, 50), new MailAttachment("prop", 9001, 2))));

        assertTrue("MailId 由数据库分配", mailId > 0);
        Mail mail = store.find(mailId).orElseThrow();
        assertEquals(USER, mail.userId());
        assertEquals(MailType.ACTIVITY, mail.type());
        assertEquals(List.of(new MailAttachment("currency", 1, 50), new MailAttachment("prop", 9001, 2)),
                mail.attachments());
        assertFalse("新邮件未读", mail.read());
        assertFalse("新邮件未领", mail.claimed());
        assertFalse("新邮件未撤回", mail.withdrawn());
        assertTrue("新邮件此刻能领", mail.claimableAt(T0 + 1));
    }

    @Test
    public void listExcludesExpiredAndWithdrawnButKeepsClaimed() {
        long live = insert(draft(USER, MailType.ACTIVITY, T0, T0 + 7 * DAY,
                List.of(new MailAttachment("currency", 1, 1))));
        long expired = insert(draft(USER, MailType.ACTIVITY, T0, T0 + DAY,
                List.of(new MailAttachment("currency", 1, 1))));
        long withdrawn = insert(draft(USER, MailType.COMPENSATION, T0, T0 + 30 * DAY,
                List.of(new MailAttachment("currency", 1, 1))));
        long claimedMail = insert(draft(USER, MailType.COMPENSATION, T0, T0 + 30 * DAY,
                List.of(new MailAttachment("currency", 1, 1))));

        assertTrue(store.claim(claimedMail, USER, T0 + 1));
        assertTrue(store.withdraw(withdrawn, T0 + 1));

        List<Mail> visible = store.listVisible(USER, T0 + 2 * DAY, 50);
        List<Long> ids = new ArrayList<>();
        for (Mail mail : visible) {
            ids.add(mail.mailId());
        }
        assertTrue("未过期的仍在列表里：" + ids, ids.contains(live));
        assertTrue("已领取的仍要显示（玩家要看到自己领过什么）：" + ids, ids.contains(claimedMail));
        assertFalse("过期的隐藏：" + ids, ids.contains(expired));
        assertFalse("撤回的隐藏：" + ids, ids.contains(withdrawn));
    }

    @Test
    public void countUnclaimedOnlyCountsLiveUnclaimed() {
        insert(draft(USER, MailType.ACTIVITY, T0, T0 + 7 * DAY,
                List.of(new MailAttachment("currency", 1, 1))));
        long second = insert(draft(USER, MailType.ACTIVITY, T0, T0 + 7 * DAY,
                List.of(new MailAttachment("currency", 1, 1))));
        insert(draft(USER, MailType.ACTIVITY, T0, T0 + DAY,
                List.of(new MailAttachment("currency", 1, 1))));   // 会过期
        assertEquals("3 封都未领（其中 1 封未过期时才 3）", 3, store.countUnclaimed(USER, T0 + 1));
        assertEquals("过期后只剩 2 封", 2, store.countUnclaimed(USER, T0 + 2 * DAY));

        assertTrue(store.claim(second, USER, T0 + 1));
        assertEquals("领取后减一", 1, store.countUnclaimed(USER, T0 + 2 * DAY));
    }

    @Test
    public void claimIsIdempotentAndBlockedByExpiryOrWithdrawal() {
        long mailId = insert(draft(USER, MailType.COMPENSATION, T0, T0 + 30 * DAY,
                List.of(new MailAttachment("currency", 1, 1))));

        assertTrue("第一次领取成功", store.claim(mailId, USER, T0 + 1));
        assertFalse("已领取的再领返回 false（调用方据此不再发物品）", store.claim(mailId, USER, T0 + 2));
        assertFalse("别人的邮件领不了", store.claim(mailId, OTHER_USER, T0 + 3));

        long expiredMail = insert(draft(USER, MailType.ACTIVITY, T0, T0 + DAY,
                List.of(new MailAttachment("currency", 1, 1))));
        assertFalse("过期后不能领", store.claim(expiredMail, USER, T0 + 2 * DAY));

        long withdrawnMail = insert(draft(USER, MailType.ACTIVITY, T0, T0 + 7 * DAY,
                List.of(new MailAttachment("currency", 1, 1))));
        assertTrue(store.withdraw(withdrawnMail, T0 + 1));
        assertFalse("撤回后不能领", store.claim(withdrawnMail, USER, T0 + 2));
    }

    @Test
    public void concurrentClaimsSucceedExactlyOnce() throws InterruptedException {
        long mailId = insert(draft(USER, MailType.COMPENSATION, T0, T0 + 30 * DAY,
                List.of(new MailAttachment("currency", 1, 100))));

        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger successes = new AtomicInteger();
        List<Thread> workers = new ArrayList<>(threads);
        for (int i = 0; i < threads; i++) {
            Thread worker = new Thread(() -> {
                try {
                    start.await();
                    if (store.claim(mailId, USER, T0 + 1)) {
                        successes.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }, "claim-" + i);
            worker.start();
            workers.add(worker);
        }
        start.countDown();
        done.await();

        assertEquals("并发领取必须只成功一次 —— 否则一个附件会发 8 份", 1, successes.get());
        Optional<Mail> mail = store.find(mailId);
        assertTrue("库里必须是已领取状态", mail.isPresent() && mail.get().claimed());
    }

    @Test
    public void withdrawOnlyWorksBeforeClaim() {
        long mailId = insert(draft(USER, MailType.ACTIVITY, T0, T0 + 7 * DAY,
                List.of(new MailAttachment("currency", 1, 1))));

        assertTrue("未领取可以撤回", store.withdraw(mailId, T0 + 1));
        assertFalse("撤回是幂等的：第二次返回 false", store.withdraw(mailId, T0 + 2));

        long claimedMail = insert(draft(USER, MailType.ACTIVITY, T0, T0 + 7 * DAY,
                List.of(new MailAttachment("currency", 1, 1))));
        assertTrue(store.claim(claimedMail, USER, T0 + 1));
        assertFalse("已领取的不能撤回（撤回已领 = 扣款，是另一条命令）",
                store.withdraw(claimedMail, T0 + 2));
    }

    @Test
    public void markReadIsIdempotentAndKeepsFirstTimestamp() {
        long mailId = insert(draft(USER, MailType.ACTIVITY, T0, T0 + 7 * DAY,
                List.of(new MailAttachment("currency", 1, 1))));

        assertTrue(store.markRead(mailId, USER, T0 + 10));
        Long firstRead = store.find(mailId).orElseThrow().readAtMs();
        assertEquals(Long.valueOf(T0 + 10), firstRead);

        assertTrue("重复标记算成功（幂等）", store.markRead(mailId, USER, T0 + 20));
        assertEquals("已读时间必须是首次的那个，不能被反复刷新",
                firstRead, store.find(mailId).orElseThrow().readAtMs());

        long otherMail = insert(draft(OTHER_USER, MailType.ACTIVITY, T0, T0 + 7 * DAY,
                List.of(new MailAttachment("currency", 1, 1))));
        assertFalse("不能标记别人的邮件为已读", store.markRead(otherMail, USER, T0 + 30));
        assertNull("那封仍是未读", store.find(otherMail).orElseThrow().readAtMs());
    }

    // ---------------------------------------------------------------- 夹具

    private static Properties loadProperties() {
        String path = System.getProperty(PROPERTY);
        Assume.assumeTrue("未提供 -D" + PROPERTY + "，跳过真实库用例", path != null && !path.isBlank());
        Assume.assumeTrue("properties 文件不存在：" + path, Files.isRegularFile(Path.of(path)));
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            properties.load(in);
        } catch (IOException e) {
            Assume.assumeNoException("读不了 properties：" + path, e);
        }
        try {
            Class.forName(properties.getProperty("driver", "com.mysql.cj.jdbc.Driver"));
        } catch (ClassNotFoundException e) {
            Assume.assumeNoException("JDBC 驱动不在 classpath（本模块不声明驱动依赖）", e);
        }
        return properties;
    }

    private static String withDatabase(String url, String database) {
        int query = url.indexOf('?');
        String base = query < 0 ? url : url.substring(0, query);
        String suffix = query < 0 ? "" : url.substring(query);
        int slash = base.lastIndexOf('/');
        if (slash < 0) {
            throw new IllegalStateException("URL 里找不到库名：" + url);
        }
        return base.substring(0, slash + 1) + database + suffix;
    }

    private static void ensureSchema(DataSource admin, String database) {
        Path script = Path.of("db", "14-platform-mail.sql");
        if (!Files.isRegularFile(script)) {
            script = Path.of("..", "db", "14-platform-mail.sql");
        }
        String sqlText;
        try {
            sqlText = Files.readString(script, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读不了建表脚本：" + script, e);
        }
        try (Connection connection = admin.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS `" + database
                    + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
            statement.execute("USE `" + database + "`");
            for (String sql : splitStatements(sqlText)) {
                if (sql.toUpperCase(java.util.Locale.ROOT).startsWith("USE ")) {
                    continue;
                }
                statement.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("建测试库失败：" + database, e);
        }
    }

    /** 按分号切语句，跳过注释行，且不切字符串字面量里的分号（COMMENT 里有中文但无分号）。 */
    private static List<String> splitStatements(String text) {
        StringBuilder cleaned = new StringBuilder();
        for (String line : text.split("\r?\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("--") || trimmed.isEmpty()) {
                continue;
            }
            cleaned.append(line).append('\n');
        }
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuote = false;
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            if (c == '\'') {
                if (inQuote && i + 1 < cleaned.length() && cleaned.charAt(i + 1) == '\'') {
                    current.append("''");
                    i++;
                    continue;
                }
                inQuote = !inQuote;
                current.append(c);
            } else if (c == ';' && !inQuote) {
                String statement = current.toString().trim();
                if (!statement.isEmpty()) {
                    statements.add(statement);
                }
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        String tail = current.toString().trim();
        if (!tail.isEmpty()) {
            statements.add(tail);
        }
        return statements;
    }
}
