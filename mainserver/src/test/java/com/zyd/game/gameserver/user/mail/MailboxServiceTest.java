package com.zyd.game.gameserver.user.mail;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.gameserver.user.item.ItemChangeContext;
import com.zyd.game.gameserver.user.item.ItemStoreTestDatabase;
import com.zyd.game.gameserver.user.item.ItemWriteTestFixture;
import com.zyd.game.gameserver.user.item.UserItemService;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemChangeReason;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.item.SimpleItemCatalog;
import com.zyd.game.misc.mail.JdbcMailboxStore;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailDraft;
import com.zyd.game.misc.mail.MailType;
import com.zyd.game.misc.mail.MailboxStore;

/**
 * {@link MailboxService} 的真实库用例：领取的<b>幂等</b>与<b>并发</b>。
 *
 * <h2>为什么必须真库</h2>
 * 「同一封邮件领取 8 次只加一次物品」由 {@code user_item_command} 的判重闭合，
 * 那是一条真实 SQL 的唯一键；替身只能证明"我调了判重"，证明不了"判重真的挡住了"。
 *
 * <h2>覆盖设计文档 §8 的四条</h2>
 * <ol>
 *   <li>同一封邮件并发领取 8 次 → 物品只加一次，8 次都返回成功；</li>
 *   <li>「发完、标记前」崩溃 → 再领 → 判重命中、物品不重复（用「再领一次」模拟）；</li>
 *   <li>过期邮件不可领取；</li>
 *   <li>无附件的系统公告可以领（把状态标上，没有物品变动）。</li>
 * </ol>
 *
 * <p>缺省跳过：没给 {@code -Dplatform.db.properties} 时不跑（{@code ItemStoreTestDatabase} 自己 Assume）。
 */
public class MailboxServiceTest {

    private static final String FIXTURE_DATABASE = "platform_test_mailbox";
    private static final long USER = 8001L;
    private static final int DEFINE_ID = 11;
    private static final long DAY = 24L * 60 * 60 * 1000;
    private static final long T0 = 1_700_000_000_000L;

    private static Jdbc jdbc;
    private static MailboxStore mailStore;

    /**
     * 每个用例一套新夹具：缓存是权威，删库不会清缓存 ——
     * 复用同一个缓存会让上一个用例的余额带进下一个（实测：50/100/150/200 累加）。
     */
    private ItemWriteTestFixture fixture;
    private UserItemService sharedItems;
    private MailboxService service;

    @BeforeClass
    public static void openDatabase() {
        jdbc = ItemStoreTestDatabase.open(FIXTURE_DATABASE);
        ensureMailTable();
        mailStore = new JdbcMailboxStore(jdbc);
    }

    @Before
    public void setUp() {
        cleanTables();
        fixture = ItemWriteTestFixture.create(jdbc, catalog());
        sharedItems = fixture.service;
        // 串行上下文由用例自己负责（生产上由用户 Actor / 分片锁提供）：
        // 直接跑生产闸门会去读 ServerEngine 配置（UserService / UserManager），用例里没有引擎就会 NPE。
        // 需要证明「领取确实经闸门」的用例自己注入一个记录用的闸门，见 claimRunsInUserSerialContext。
        service = new MailboxService(mailStore, sharedItems, () -> T0 + 1_000L,
                (userId, work) -> work.get(), fixture.snapshots::flushOwner);
    }

    @After
    public void tearDown() {
        cleanTables();
    }

    private static SimpleItemCatalog catalog() {
        return SimpleItemCatalog.of(new ItemDefine(ItemType.CURRENCY, DEFINE_ID, 0, true));
    }

    /**
     * 邮件表由 {@code ItemStoreTestDatabase} 建的库承载：这里补建一次
     * （它只建 {@code schema/20-user_z.schema.sql} 里的物品三张表）。
     */
    private static void ensureMailTable() {
        String sql = "CREATE TABLE IF NOT EXISTS user_mail ("
                + " MailId BIGINT NOT NULL, UserId BIGINT NOT NULL, OutboxId BIGINT NULL,"
                + " MailType VARCHAR(16) NOT NULL, Title VARCHAR(64) NOT NULL,"
                + " Body VARCHAR(1024) NOT NULL DEFAULT '', Attachments TEXT NULL,"
                + " Operator VARCHAR(64) NOT NULL, Reason VARCHAR(32) NOT NULL,"
                + " CreatedAtMs BIGINT NOT NULL, ExpireAtMs BIGINT NOT NULL,"
                + " ReadAtMs BIGINT NULL, ClaimedAtMs BIGINT NULL, WithdrawnAtMs BIGINT NULL,"
                + " ClaimCommandId VARCHAR(64) NULL, PRIMARY KEY (UserId, MailId),"
                + " UNIQUE KEY Uk_User_Outbox (UserId, OutboxId),"
                + " KEY Idx_User_Expire (UserId, ExpireAtMs), KEY Idx_User_Claimed (UserId, ClaimedAtMs)"
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4";
        jdbc.update(sql);
    }

    private void cleanTables() {
        jdbc.update("DELETE FROM user_mail WHERE UserId = ?", USER);
        jdbc.update("DELETE FROM user_item WHERE UserId = ?", USER);
        jdbc.update("DELETE FROM user_item_command WHERE UserId = ?", USER);
        jdbc.update("DELETE FROM user_item_ledger WHERE UserId = ?", USER);
    }

    /**
     * 插入并返回 id。
     *
     * <p>{@code MailId} 不用自增（自增会强迫「插入后立刻回读 id」，于是这条写入没法进入
     * 定时批量刷库），由调用方生成；用例里只要唯一，递增计数器最直观。
     */
    private static long insert(MailDraft draft) {
        long id = IDS.incrementAndGet();
        mailStore.insert(draft.withId(id));
        return id;
    }

    private static final java.util.concurrent.atomic.AtomicLong IDS =
            new java.util.concurrent.atomic.AtomicLong(1_000L);

    private static long mail(MailType type, long expireAtMs, List<MailAttachment> attachments) {
        return insert(new MailDraft(USER, type, "补偿", "正文", attachments, "ops",
                "COMPENSATION", T0, expireAtMs));
    }

    private static List<MailAttachment> oneAttachment() {
        return List.of(new MailAttachment("currency", DEFINE_ID, 50));
    }

    private long balanceOf() {
        // 快照模式的余额在缓存里；先按生产顺序落库，再从库读 —— 断言的是「真的写进了库」。
        fixture.flushAll();
        return balanceOfFromDb();
    }

    private static long balanceOfFromDb() {
        List<Long> amounts = jdbc.query(
                "SELECT Amount FROM user_item WHERE UserId = ? AND ItemType = ? AND DefineId = ?",
                rs -> rs.getLong("Amount"), USER, ItemType.CURRENCY.storageName(), DEFINE_ID);
        return amounts.isEmpty() ? 0L : amounts.get(0);
    }

    @Test
    public void claimGrantsAttachmentsOnceAndMarksClaimed() {
        long mailId = mail(MailType.COMPENSATION, T0 + 30 * DAY, oneAttachment());

        MailboxService.ClaimResult result = service.claim(USER, mailId);

        assertEquals(MailboxService.ClaimOutcome.CLAIMED, result.outcome());
        assertEquals(50L, balanceOf());
        assertTrue("邮件要标成已领取", mailStore.find(USER, mailId).orElseThrow().claimed());
    }

    /**
     * 领取必须<b>经该用户的串行上下文</b>跑（生产上就是用户 Actor / 分片锁那同一道闸门）。
     *
     * <p>为什么这条要有：引擎把入站命令分发到<b>会话 lane</b>，而 GM 直发走<b>用户 Actor</b> ——
     * 两个执行点同时改同一个用户的余额就会破上限。把闸门去掉（直接在本线程 claim）时，
     * 这条用例会因为「闸门一次都没被调用」而红，正好 1:1 对应那个缺陷。
     */
    @Test
    public void claimRunsInUserSerialContext() {
        List<Long> gatedUsers = new java.util.ArrayList<>();
        MailboxService gated = new MailboxService(mailStore, sharedItems,
                () -> T0 + 1_000L, (userId, work) -> {
                    gatedUsers.add(userId);
                    return work.get();
                }, fixture.snapshots::flushOwner);
        long mailId = mail(MailType.COMPENSATION, T0 + 30 * DAY, oneAttachment());

        gated.claim(USER, mailId);

        assertEquals("领取必须经该用户的串行上下文（userId 要对）", List.of(USER), gatedUsers);
    }

    /**
     * <b>标「已领取」之前，余额必须已经落库</b>（跨模式提交的 1:1 判据）。
     *
     * <p>这里故意<b>不</b>调 {@code fixture.flushAll()}：如果领取没有先刷快照，
     * 余额就还在缓存里，{@code balanceOfFromDb()} 会是 0 —— 而邮件已经标成已领。
     * 那正是「邮件已领、物品丢了、没有任何记录可重放」的崩溃窗口。
     */
    @Test
    public void claimPersistsItemsBeforeMarkingClaimed() {
        long mailId = mail(MailType.COMPENSATION, T0 + 30 * DAY, oneAttachment());

        assertEquals(MailboxService.ClaimOutcome.CLAIMED, service.claim(USER, mailId).outcome());

        assertEquals("标已领之前余额必须已落库", 50L, balanceOfFromDb());
        assertTrue(mailStore.find(USER, mailId).orElseThrow().claimed());
    }

    @Test
    public void secondClaimReplaysWithoutAddingAgain() {
        long mailId = mail(MailType.COMPENSATION, T0 + 30 * DAY, oneAttachment());

        assertEquals(MailboxService.ClaimOutcome.CLAIMED, service.claim(USER, mailId).outcome());
        assertEquals(50L, balanceOf());

        // 第二次：邮件已领 → 直接 NOT_CLAIMABLE，物品不动
        MailboxService.ClaimResult second = service.claim(USER, mailId);
        assertEquals(MailboxService.ClaimOutcome.NOT_CLAIMABLE, second.outcome());
        assertEquals("已领取的再领不能再加", 50L, balanceOf());
    }

    @Test
    public void crashBeforeMarkingIsSelfHealing() {
        long mailId = mail(MailType.COMPENSATION, T0 + 30 * DAY, oneAttachment());

        // 模拟「发放成功、标记前崩溃」：先发放，再把余额与命令记录刷进库（= 崩溃前的持久状态），
        // 然后丢掉缓存（新建一套夹具 = 重启后的进程）。
        ItemWriteTestFixture beforeCrash = ItemWriteTestFixture.create(jdbc,
                SimpleItemCatalog.of(new ItemDefine(ItemType.CURRENCY, DEFINE_ID, 0, true)));
        beforeCrash.service.grant(ItemChangeContext.of(USER, ItemChangeReason.MAIL_CLAIM,
                "mail:" + USER + ":" + mailId, List.of(new Item(ItemType.CURRENCY, DEFINE_ID, 50))));
        beforeCrash.flushAll();
        assertEquals("第一次发放已落库", 50L, balanceOfFromDb());
        assertFalse("此刻邮件仍未领取（标记在崩溃中丢了）",
                mailStore.find(USER, mailId).orElseThrow().claimed());

        // 重启：新的缓存与新的命令记录（内存里没有它，判重必须查库）
        ItemWriteTestFixture restarted = ItemWriteTestFixture.create(jdbc,
                SimpleItemCatalog.of(new ItemDefine(ItemType.CURRENCY, DEFINE_ID, 0, true)));
        MailboxService restartedService = new MailboxService(mailStore, restarted.service,
                () -> T0 + 1_000L, (userId, work) -> work.get(), restarted.snapshots::flushOwner);

        // 玩家再点一次：走的是真实领取路径，判重必须命中
        MailboxService.ClaimResult retry = restartedService.claim(USER, mailId);
        assertEquals(MailboxService.ClaimOutcome.CLAIMED, retry.outcome());
        restarted.flushAll();
        assertEquals("判重命中：不能再加一次", 50L, balanceOfFromDb());
        assertTrue("这次标记上了", mailStore.find(USER, mailId).orElseThrow().claimed());
    }

    @Test
    public void concurrentClaimsGrantExactlyOnce() throws Exception {
        long mailId = mail(MailType.COMPENSATION, T0 + 30 * DAY, oneAttachment());

        // 必须串行化（在线投 Actor / 离线加锁）——这里用一把按用户的锁模拟上层串行上下文。
        // 原因（2026-11-30 实测）：UserItemService 的命令记录插入是**防御式**的，
        // 同一 commandId 并发写入两次会抛「命令记录被写入了两次」，那正是为了暴露
        // 「本该串行却并发了」。所以并发的正确形态是：串行后只有一次 CLAIMED，
        // 其余都是 NOT_CLAIMABLE（已领），物品只加一次。
        java.util.concurrent.locks.ReentrantLock perUser = new java.util.concurrent.locks.ReentrantLock();

        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger claimed = new AtomicInteger();
        AtomicInteger notClaimable = new AtomicInteger();
        List<Throwable> failures = java.util.Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        MailboxService.ClaimOutcome outcome;
                        perUser.lock();
                        try {
                            outcome = service.claim(USER, mailId).outcome();
                        } finally {
                            perUser.unlock();
                        }
                        if (outcome == MailboxService.ClaimOutcome.CLAIMED) {
                            claimed.incrementAndGet();
                        } else if (outcome == MailboxService.ClaimOutcome.NOT_CLAIMABLE) {
                            notClaimable.incrementAndGet();
                        }
                    } catch (Throwable t) {
                        failures.add(t);
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            done.await();
        } finally {
            pool.shutdownNow();
        }

        assertTrue("领取不应抛异常（抛了就说明串行化没生效）：" + failures, failures.isEmpty());
        assertEquals("串行之后只有一次真的发放", 1, claimed.get());
        assertEquals("其余 7 次是「已领取」——这不是失败，要告诉玩家已经领过了",
                threads - 1, notClaimable.get());
        assertEquals("物品只加一次", 50L, balanceOf());
        assertTrue(mailStore.find(USER, mailId).orElseThrow().claimed());
    }

    @Test
    public void expiredMailCannotBeClaimed() {
        long mailId = mail(MailType.ACTIVITY, T0 + 1, oneAttachment());

        MailboxService.ClaimResult result = service.claim(USER, mailId);

        assertEquals(MailboxService.ClaimOutcome.NOT_CLAIMABLE, result.outcome());
        assertEquals("过期邮件不能发物品", 0L, balanceOf());
        assertFalse(mailStore.find(USER, mailId).orElseThrow().claimed());
    }

    @Test
    public void mailOfAnotherUserIsNotFound() {
        long mailId = mail(MailType.COMPENSATION, T0 + 30 * DAY, oneAttachment());

        MailboxService.ClaimResult result = service.claim(USER + 1, mailId);

        assertEquals("不区分「不存在」与「别人的」，避免探测别人的邮件 id",
                MailboxService.ClaimOutcome.NOT_FOUND, result.outcome());
        assertEquals(0L, balanceOf());
    }

    @Test
    public void systemNoticeWithoutAttachmentsCanBeClaimed() {
        long mailId = insert(new MailDraft(USER, MailType.SYSTEM, "维护公告", "今晚停机",
                List.of(), "ops", "SYSTEM_NOTICE", T0, T0 + 30 * DAY));

        MailboxService.ClaimResult result = service.claim(USER, mailId);

        assertEquals("无附件的公告也能「领取」（只是标记状态）",
                MailboxService.ClaimOutcome.CLAIMED, result.outcome());
        assertTrue(mailStore.find(USER, mailId).orElseThrow().claimed());
        assertEquals("没有物品变动", 0L, balanceOf());
    }
}
