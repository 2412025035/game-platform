package com.zyd.game.gameserver.user.mail;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;

import javax.sql.DataSource;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.gameserver.db.shard.ShardRouter;
import com.zyd.game.gameserver.db.shard.ZoneUserShardRouter;
import com.zyd.game.gameserver.user.item.CommandJournalSink;
import com.zyd.game.gameserver.user.item.CommandRow;
import com.zyd.game.gameserver.user.item.ItemShardTestSupport;
import com.zyd.game.gameserver.user.item.ItemSnapshot;
import com.zyd.game.gameserver.user.item.ItemSnapshotSource;
import com.zyd.game.gameserver.user.item.JdbcItemCommandRecordStore;
import com.zyd.game.gameserver.user.item.JournalItemAuditStore;
import com.zyd.game.gameserver.user.item.JournalItemCommandRecordStore;
import com.zyd.game.gameserver.user.item.LedgerJournalSink;
import com.zyd.game.gameserver.user.item.LedgerRow;
import com.zyd.game.gameserver.user.item.SnapshotItemStore;
import com.zyd.game.gameserver.user.item.UserItemService;
import com.zyd.game.gameserver.zone.config.UserDbRouteTable;
import com.zyd.game.gameserver.zone.config.ZoneUserIdCodec;
import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.item.SimpleItemCatalog;
import com.zyd.game.misc.mail.Mail;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailDraft;
import com.zyd.game.misc.mail.MailType;
import com.zyd.game.misc.mail.broadcast.MailBroadcast;
import com.zyd.game.misc.mail.broadcast.MailBroadcastDraft;
import com.zyd.game.misc.mail.broadcast.MailBroadcastScope;
import com.zyd.game.misc.mail.broadcast.MailBroadcastStore;
import com.zyd.game.misc.storage.PlatformWriteModes;
import com.zyd.game.misc.storage.append.AppendOnlyJournal;
import com.zyd.game.misc.storage.snapshot.SnapshotStore;

/**
 * <b>邮件链路的真实双分片用例</b>：两个独立 MySQL 玩家分片 + 区号前缀路由 + 广播懒状态。
 *
 * <h2>为什么不能只用 RecordingShardExecutor</h2>
 * {@link ShardedMailboxStoreTest} 已经证明「SQL 交给哪个执行器」，但证明不了
 * 「两个真库里各只有一个用户的邮件、数字序号各从 1 开始、广播状态只懒写在本人分片」。
 * 这几种错法都不会抛异常，只会让玩家看到别人的/看不到自己的 —— 只有真库能回答。
 *
 * <h2>覆盖</h2>
 * <ul>
 *   <li>普通邮件：投递、持久发号、已读/领取都按 {@code userId} 的区号前缀落到各自分片；</li>
 *   <li>广播懒状态：未操作前两个分片都没有 {@code mail_broadcast_state} 行；
 *       已读/领取只写本人分片，同一 {@code BroadcastId} 的另一个玩家互不可见；</li>
 *   <li>广播领取：命令 {@code broadcast:<id>:<userId>} 与物品都落本人分片，
 *       另一分片零污染。</li>
 * </ul>
 *
 * <p>缺省跳过：没给 {@code -Dplatform.db.properties} 时不跑。
 */
public class DualShardMailRealDbTest {

    private static final String DB_A = "platform_test_mail_shard_a";
    private static final String DB_B = "platform_test_mail_shard_b";
    private static final int ZONE_A = 17;
    private static final int ZONE_B = 18;
    private static final long USER_A = ZoneUserIdCodec.encode(ZONE_A, 1);
    private static final long USER_B = ZoneUserIdCodec.encode(ZONE_B, 1);
    private static final int DEFINE_ID = 11;
    private static final long NOW = 1_800_000_000_000L;
    private static final long DAY = 86_400_000L;

    private Jdbc jdbcA;
    private Jdbc jdbcB;
    private ShardedMailboxStore mailStore;
    private ShardedBroadcastStateStore stateStore;
    private ShardedItems items;

    @BeforeClass
    public static void registerWriteModes() {
        PlatformWriteModes.ensureRegistered();
    }

    @Before
    public void setUp() {
        Properties properties = ItemShardTestSupport.loadProperties();
        String url = properties.getProperty("url");
        String user = properties.getProperty("user");
        String password = properties.getProperty("password");
        DataSource admin = new DriverManagerDataSource(url, user, password);
        ItemShardTestSupport.ensureSchema(admin, DB_A);
        ItemShardTestSupport.ensureSchema(admin, DB_B);

        jdbcA = new Jdbc(new DriverManagerDataSource(
                ItemShardTestSupport.withDatabase(url, DB_A), user, password));
        jdbcB = new Jdbc(new DriverManagerDataSource(
                ItemShardTestSupport.withDatabase(url, DB_B), user, password));
        clean(jdbcA);
        clean(jdbcB);

        UserDbRouteTable routeTable = UserDbRouteTable.of(
                Map.of(ZONE_A, DB_A, ZONE_B, DB_B), Set.of(ZONE_A, ZONE_B), Map.of());
        Map<String, Jdbc> executors = Map.of(DB_A, jdbcA, DB_B, jdbcB);

        mailStore = new ShardedMailboxStore(router(routeTable, executors, "user_mail"));
        stateStore = new ShardedBroadcastStateStore(
                router(routeTable, executors, "mail_broadcast_state"));
        items = new ShardedItems(
                router(routeTable, executors, "user_item"),
                router(routeTable, executors, "user_item_command"),
                router(routeTable, executors, "user_item_ledger"));
    }

    @After
    public void tearDown() {
        if (jdbcA != null) {
            clean(jdbcA);
        }
        if (jdbcB != null) {
            clean(jdbcB);
        }
    }

    @Test
    public void normalMailIsStoredAndClaimedInOwnersShard() {
        MailDraft draftA = draft(USER_A, "A 奖励", 50);
        MailDraft draftB = draft(USER_B, "B 奖励", 30);

        assertEquals(Optional.of(1L), mailStore.deliverIfAbsent("gm:req1:" + USER_A, draftA));
        assertEquals("MailId 是每用户独立序号：B 的第一封也是 1",
                Optional.of(1L), mailStore.deliverIfAbsent("gm:req1:" + USER_B, draftB));
        assertTrue("同键重投幂等，不新增行",
                mailStore.deliverIfAbsent("gm:req1:" + USER_A, draftA).isEmpty());

        assertMailRow(jdbcA, USER_A, 1L, "gm:req1:" + USER_A, "mail:" + USER_A + ":1");
        assertMailRow(jdbcB, USER_B, 1L, "gm:req1:" + USER_B, "mail:" + USER_B + ":1");
        assertEquals("A 分片不含 B 的信", 0,
                count(jdbcA, "SELECT COUNT(*) FROM user_mail WHERE UserId=?", USER_B));
        assertEquals("B 分片不含 A 的信", 0,
                count(jdbcB, "SELECT COUNT(*) FROM user_mail WHERE UserId=?", USER_A));
        assertEquals("A 分片的持久序号只推进自己的", 2L,
                jdbcA.queryLong("SELECT NextMailId FROM user_mail_seq WHERE UserId=?", USER_A)
                        .orElseThrow());
        assertEquals("B 分片独立推进", 2L,
                jdbcB.queryLong("SELECT NextMailId FROM user_mail_seq WHERE UserId=?", USER_B)
                        .orElseThrow());
        assertEquals("A 分片没有 B 的序号行", 0,
                count(jdbcA, "SELECT COUNT(*) FROM user_mail_seq WHERE UserId=?", USER_B));

        assertEquals(List.of(1L), mailStore.listVisible(USER_A, NOW, 10).stream()
                .map(Mail::mailId).toList());
        assertEquals(List.of(1L), mailStore.listVisible(USER_B, NOW, 10).stream()
                .map(Mail::mailId).toList());

        MailboxService mailbox = new MailboxService(mailStore, items.service,
                () -> NOW + 1_000L, (userId, work) -> work.get(), items.snapshots::flushOwner);
        assertEquals(MailboxService.ClaimOutcome.CLAIMED, mailbox.claim(USER_A, 1L).outcome());
        assertEquals("A 的物品只落 A 分片", Long.valueOf(50L),
                ItemShardTestSupport.amountOf(jdbcA, USER_A));
        assertNull("B 分片不应出现 A 的物品",
                ItemShardTestSupport.amountOf(jdbcB, USER_A));
        assertNull("B 的信还没领", ItemShardTestSupport.amountOf(jdbcB, USER_B));

        assertEquals(MailboxService.ClaimOutcome.CLAIMED, mailbox.claim(USER_B, 1L).outcome());
        assertEquals("B 的物品落 B 分片", Long.valueOf(30L),
                ItemShardTestSupport.amountOf(jdbcB, USER_B));
        assertNull("A 分片不应出现 B 的物品",
                ItemShardTestSupport.amountOf(jdbcA, USER_B));

        assertEquals("A 分片自己的邮件标已领", 1, count(jdbcA,
                "SELECT COUNT(*) FROM user_mail WHERE UserId=? AND MailId=? AND ClaimedAtMs IS NOT NULL",
                USER_A, 1L));
        assertEquals("B 分片自己的邮件标已领", 1, count(jdbcB,
                "SELECT COUNT(*) FROM user_mail WHERE UserId=? AND MailId=? AND ClaimedAtMs IS NOT NULL",
                USER_B, 1L));

        items.flush();
        assertEquals("A 的领取命令只落 A 分片", 1, count(jdbcA,
                "SELECT COUNT(*) FROM user_item_command WHERE CommandId=?", "mail:" + USER_A + ":1"));
        assertEquals(0, count(jdbcB,
                "SELECT COUNT(*) FROM user_item_command WHERE CommandId=?", "mail:" + USER_A + ":1"));
        assertEquals("B 的领取命令只落 B 分片", 1, count(jdbcB,
                "SELECT COUNT(*) FROM user_item_command WHERE CommandId=?", "mail:" + USER_B + ":1"));
        assertEquals(0, count(jdbcA,
                "SELECT COUNT(*) FROM user_item_command WHERE CommandId=?", "mail:" + USER_B + ":1"));
    }

    @Test
    public void broadcastStateIsLazyAndLivesInOwnersShard() {
        long broadcastId = 42L;
        assertEquals("懒状态：操作前 A 分片没有行", 0,
                count(jdbcA, "SELECT COUNT(*) FROM mail_broadcast_state"));
        assertEquals("懒状态：操作前 B 分片没有行", 0,
                count(jdbcB, "SELECT COUNT(*) FROM mail_broadcast_state"));

        assertTrue(stateStore.markRead(USER_A, broadcastId, NOW));
        assertEquals(1, count(jdbcA,
                "SELECT COUNT(*) FROM mail_broadcast_state WHERE UserId=? AND BroadcastId=?"
                        + " AND ReadAtMs=? AND ClaimedAtMs IS NULL",
                USER_A, broadcastId, NOW));
        assertEquals("A 的已读不会在 B 分片建行", 0,
                count(jdbcB, "SELECT COUNT(*) FROM mail_broadcast_state"));
        assertTrue(stateStore.find(USER_A, broadcastId).orElseThrow().read());
        assertTrue("B 看不到 A 的状态", stateStore.find(USER_B, broadcastId).isEmpty());

        assertTrue(stateStore.claim(USER_B, broadcastId, NOW + 5L,
                "broadcast:" + broadcastId + ":" + USER_B));
        assertEquals(1, count(jdbcB,
                "SELECT COUNT(*) FROM mail_broadcast_state WHERE UserId=? AND BroadcastId=?"
                        + " AND ClaimedAtMs=? AND ClaimCommandId=?",
                USER_B, broadcastId, NOW + 5L, "broadcast:" + broadcastId + ":" + USER_B));
        assertEquals("B 的领取不改 A 分片的行", 1, count(jdbcA,
                "SELECT COUNT(*) FROM mail_broadcast_state WHERE UserId=? AND BroadcastId=?"
                        + " AND ReadAtMs=? AND ClaimedAtMs IS NULL",
                USER_A, broadcastId, NOW));
        assertTrue("同一广播 A 仍未领", !stateStore.find(USER_A, broadcastId).orElseThrow().claimed());
        assertTrue("B 已领", stateStore.find(USER_B, broadcastId).orElseThrow().claimed());
        assertEquals(0, count(jdbcA,
                "SELECT COUNT(*) FROM mail_broadcast_state WHERE UserId=?", USER_B));
        assertEquals(0, count(jdbcB,
                "SELECT COUNT(*) FROM mail_broadcast_state WHERE UserId=?", USER_A));
    }

    @Test
    public void broadcastClaimGrantsItemsAndWritesStateInOwnersShard() {
        long broadcastId = 9L;
        MailBroadcast broadcast = new MailBroadcast(broadcastId, "ops", "key", "digest",
                MailBroadcastScope.ALL, null, true, MailType.COMPENSATION, "全服补偿", "正文",
                List.of(new MailAttachment("currency", DEFINE_ID, 40)), "COMPENSATION",
                NOW - DAY, NOW + DAY, false, null, List.of());
        BroadcastMailboxService service = new BroadcastMailboxService(
                singleBroadcastStore(broadcast), stateStore, items.service,
                items.snapshots::flushOwner, (userId, work) -> work.get(),
                () -> NOW + 1_000L, userId -> 0L);

        assertEquals("领取前 A 分片没有懒状态行", 0,
                count(jdbcA, "SELECT COUNT(*) FROM mail_broadcast_state"));
        assertEquals("领取前 B 分片没有懒状态行", 0,
                count(jdbcB, "SELECT COUNT(*) FROM mail_broadcast_state"));

        assertEquals(MailboxService.ClaimOutcome.CLAIMED, service.claim(USER_A, broadcastId).outcome());
        assertEquals("A 的物品落 A 分片", Long.valueOf(40L),
                ItemShardTestSupport.amountOf(jdbcA, USER_A));
        assertNull("B 分片没有 A 的物品", ItemShardTestSupport.amountOf(jdbcB, USER_A));
        assertEquals(1, count(jdbcA,
                "SELECT COUNT(*) FROM mail_broadcast_state WHERE UserId=? AND BroadcastId=?"
                        + " AND ClaimedAtMs IS NOT NULL AND ClaimCommandId=?",
                USER_A, broadcastId, broadcast.claimCommandId(USER_A)));
        assertEquals("B 分片仍无状态", 0,
                count(jdbcB, "SELECT COUNT(*) FROM mail_broadcast_state"));

        assertEquals(MailboxService.ClaimOutcome.CLAIMED, service.claim(USER_B, broadcastId).outcome());
        assertEquals("B 的物品落 B 分片", Long.valueOf(40L),
                ItemShardTestSupport.amountOf(jdbcB, USER_B));
        assertNull("A 分片没有 B 的物品", ItemShardTestSupport.amountOf(jdbcA, USER_B));
        assertEquals(1, count(jdbcB,
                "SELECT COUNT(*) FROM mail_broadcast_state WHERE UserId=? AND BroadcastId=?"
                        + " AND ClaimedAtMs IS NOT NULL AND ClaimCommandId=?",
                USER_B, broadcastId, broadcast.claimCommandId(USER_B)));
        assertEquals("A 分片状态不受 B 影响", 1,
                count(jdbcA, "SELECT COUNT(*) FROM mail_broadcast_state"));

        assertEquals("重复领取返回不可领",
                MailboxService.ClaimOutcome.NOT_CLAIMABLE, service.claim(USER_A, broadcastId).outcome());
        assertEquals("物品只加一次", Long.valueOf(40L),
                ItemShardTestSupport.amountOf(jdbcA, USER_A));

        items.flush();
        assertEquals("A 的广播命令只落 A 分片", 1, count(jdbcA,
                "SELECT COUNT(*) FROM user_item_command WHERE CommandId=?",
                broadcast.claimCommandId(USER_A)));
        assertEquals(0, count(jdbcB,
                "SELECT COUNT(*) FROM user_item_command WHERE CommandId=?",
                broadcast.claimCommandId(USER_A)));
        assertEquals("B 的广播命令只落 B 分片", 1, count(jdbcB,
                "SELECT COUNT(*) FROM user_item_command WHERE CommandId=?",
                broadcast.claimCommandId(USER_B)));
        assertEquals(0, count(jdbcA,
                "SELECT COUNT(*) FROM user_item_command WHERE CommandId=?",
                broadcast.claimCommandId(USER_B)));
    }

    private static ZoneUserShardRouter router(UserDbRouteTable table, Map<String, Jdbc> executors,
                                              String tableName) {
        return new ZoneUserShardRouter(() -> table, executors::get, tableName);
    }

    private static MailDraft draft(long userId, String title, long amount) {
        return new MailDraft(userId, MailType.COMPENSATION, title, "正文",
                List.of(new MailAttachment("currency", DEFINE_ID, amount)),
                "ops", "COMPENSATION", NOW - 1_000L, NOW + DAY);
    }

    private static void assertMailRow(Jdbc jdbc, long userId, long mailId,
                                      String sourceCommandId, String claimCommandId) {
        assertEquals(1, count(jdbc,
                "SELECT COUNT(*) FROM user_mail WHERE UserId=? AND MailId=?"
                        + " AND SourceCommandId=? AND ClaimCommandId=?",
                userId, mailId, sourceCommandId, claimCommandId));
    }

    private static int count(Jdbc jdbc, String sql, Object... args) {
        return jdbc.query(sql, rs -> rs.getInt(1), args).get(0);
    }

    private static void clean(Jdbc jdbc) {
        jdbc.update("DELETE FROM user_mail");
        jdbc.update("DELETE FROM user_mail_seq");
        jdbc.update("DELETE FROM mail_broadcast_state");
        jdbc.update("DELETE FROM user_item");
        jdbc.update("DELETE FROM user_item_command");
        jdbc.update("DELETE FROM user_item_ledger");
    }

    private static MailBroadcastStore singleBroadcastStore(MailBroadcast broadcast) {
        return new MailBroadcastStore() {
            @Override
            public Optional<MailBroadcast> findByIdempotencyKey(String operator, String idempotencyKey) {
                return Optional.empty();
            }

            @Override
            public Optional<MailBroadcast> find(long broadcastId) {
                return broadcast.broadcastId() == broadcastId
                        ? Optional.of(broadcast) : Optional.empty();
            }

            @Override
            public void insert(long broadcastId, String operator, MailBroadcastDraft draft) {
                throw new UnsupportedOperationException("双分片用例只用只读模板");
            }

            @Override
            public boolean terminate(long broadcastId, long nowMs) {
                return false;
            }

            @Override
            public List<MailBroadcast> listForOriginZone(int originZoneId, long nowMs, int limit) {
                return List.of(broadcast);
            }
        };
    }

    private static SimpleItemCatalog catalog() {
        return SimpleItemCatalog.of(new ItemDefine(ItemType.CURRENCY, DEFINE_ID, 0, true));
    }

    /** 物品写路径按用户分片，装配顺序与生产一致：余额快照 → 命令记录 → 流水。 */
    private static final class ShardedItems {

        final SnapshotStore<Long, ItemSnapshot> snapshots;
        final AppendOnlyJournal<CommandRow> commandJournal;
        final AppendOnlyJournal<LedgerRow> ledgerJournal;
        final UserItemService service;

        ShardedItems(ShardRouter itemRouter, ShardRouter commandRouter, ShardRouter ledgerRouter) {
            snapshots = new SnapshotStore<>("user_item", new ItemSnapshotSource(itemRouter));
            SnapshotItemStore itemStore = new SnapshotItemStore(snapshots);
            commandJournal = new AppendOnlyJournal<>("user_item_command",
                    new CommandJournalSink(commandRouter), CommandRow.CODEC, 1_000, 100, null);
            ledgerJournal = new AppendOnlyJournal<>("user_item_ledger",
                    new LedgerJournalSink(ledgerRouter), LedgerRow.CODEC, 1_000, 100, null);
            JournalItemCommandRecordStore commandStore = new JournalItemCommandRecordStore(
                    commandJournal, new JdbcItemCommandRecordStore(commandRouter));
            JournalItemAuditStore auditStore = new JournalItemAuditStore(ledgerJournal);
            service = new UserItemService(catalog(), itemStore, auditStore, commandStore);
        }

        void flush() {
            snapshots.flush();
            commandJournal.flush();
            ledgerJournal.flush();
        }
    }
}
