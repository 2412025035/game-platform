package com.zyd.game.gameserver.ops.mail;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.Test;

import com.zyd.game.misc.mail.MailDraft;
import com.zyd.game.misc.mail.MailType;
import com.zyd.game.misc.mail.outbox.MailOutboxStore;
import com.zyd.game.misc.mail.outbox.OutboxMail;

/**
 * {@link MailOutboxDeliverer} 的投递规则（用替身仓储，不连库）。
 *
 * <h2>为什么这些用例值得存在</h2>
 * 几条规则一旦写反，<b>不会报错</b>，只会表现成「玩家收不到 / 收到已撤回的邮件 / 奖励被删掉」：
 * <ul>
 *   <li>过期判在插入之前（否则过期邮件照样进邮箱，玩家看到一封点不动的信）；</li>
 *   <li>懒删除放在投递<b>之后</b>（先删再投：插入失败就白删了老邮件）；</li>
 *   <li>只删「附件已领取 / 无附件」的邮件（删未领取的 = 吞掉玩家还没拿到的东西）；</li>
 *   <li>分片异常必须保持 PENDING（判成永久失败会把一次网络抖动变成「这封信永远不发」）。</li>
 * </ul>
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code MailOutboxDeliverer} 里的 {@code row.expiredAt(nowMs)} 删掉 →
 * {@link #expiredMailIsPermanentlyFailedWithoutTouchingShard()} 红；
 * 把 {@code catch (UnroutableUserException)} 与 {@code catch (RuntimeException)} 的顺序对调
 * （父类在前）→ {@link #unroutableUserIsPermanentFailure()} 红；
 * 把 {@code pruneAfterDelivery} 挪到插入之前 → {@link #overLimitPrunesOldestDeletableAfterInsert()}
 * 的调用顺序断言（{@code insert} 必须在 {@code prune} 之前）红。
 */
public class MailOutboxDelivererTest {

    private static final long NOW = 10_000L;

    private static final long USER = 180000001L;

    // ------------------------------------------------------------------ 投递

    @Test
    public void expiredMailIsPermanentlyFailedWithoutTouchingShard() {
        OutboxMail row = mail(1L, NOW - 2000, NOW);
        FakeOutbox outbox = new FakeOutbox().pending(row);
        FakeShards shards = new FakeShards();

        MailOutboxDeliverer.DeliverReport report =
                new MailOutboxDeliverer(outbox, shards, 500, true).deliver(NOW, 200);

        assertEquals(1, report.failed());
        assertEquals(0, report.delivered());
        assertEquals(List.of("markFailed:1"), outbox.writes);
        assertTrue("过期邮件不该连分片：" + shards.calls, shards.calls.isEmpty());
    }

    @Test
    public void deliveredMailIsInsertedThenMarkedDelivered() {
        OutboxMail row = mail(3L, NOW - 1000, NOW + 1000);
        FakeOutbox outbox = new FakeOutbox().pending(row);
        FakeShards shards = new FakeShards();

        MailOutboxDeliverer.DeliverReport report =
                new MailOutboxDeliverer(outbox, shards, 500, true).deliver(NOW, 200);

        assertEquals(1, report.delivered());
        assertEquals(0, report.alreadyPresent());
        assertEquals(0, report.failed());
        assertEquals("插入之后才腾地方（先删再投，插入失败就白删了老邮件）",
                List.of("insert", "prune:500:3"), shards.calls);
        assertEquals(List.of("markDelivered:3"), outbox.writes);
    }

    @Test
    public void overLimitPrunesOldestDeletableAfterInsert() {
        OutboxMail row = mail(3L, NOW - 1000, NOW + 1000);
        FakeOutbox outbox = new FakeOutbox().pending(row);
        FakeShards shards = new FakeShards().total(500).deletable(3).pruned(1);

        MailOutboxDeliverer.DeliverReport report =
                new MailOutboxDeliverer(outbox, shards, 500, true).deliver(NOW, 200);

        assertEquals("上限是懒删除，不是拒收：新邮件照样投递", 1, report.delivered());
        assertEquals(0, report.failed());
        assertTrue("报告要说清删了几封：" + report.outcomes().get(0).detail(),
                report.outcomes().get(0).detail().contains("删了最早的 1 封"));
        assertEquals("刚投进去的那封（outboxId=3）不能被删",
                List.of("insert", "prune:500:3"), shards.calls);
    }

    @Test
    public void allUnclaimedAttachmentsAreKeptEvenOverLimit() {
        OutboxMail row = mail(4L, NOW - 1000, NOW + 1000);
        FakeOutbox outbox = new FakeOutbox().pending(row);
        // 600 封全是未领取的附件邮件 → 一封都不可删；新邮件依旧保存。
        FakeShards shards = new FakeShards().total(600).deletable(0).pruned(0);

        MailOutboxDeliverer.DeliverReport report =
                new MailOutboxDeliverer(outbox, shards, 500, true).deliver(NOW, 200);

        assertEquals("不可删的一封都不删，但新邮件仍要投递", 1, report.delivered());
        assertEquals(0, report.failed());
        assertEquals("没有删除就不该在报告里写删除", "", report.outcomes().get(0).detail());
        assertEquals(List.of("insert", "prune:500:4"), shards.calls);
    }

    @Test
    public void alreadyPresentRowIsStillMarkedDelivered() {
        OutboxMail row = mail(5L, NOW - 1000, NOW + 1000);
        FakeOutbox outbox = new FakeOutbox().pending(row);
        FakeShards shards = new FakeShards().insertAffects(0);

        MailOutboxDeliverer.DeliverReport report =
                new MailOutboxDeliverer(outbox, shards, 500, true).deliver(NOW, 200);

        assertEquals(0, report.delivered());
        assertEquals(1, report.alreadyPresent());
        assertEquals("已存在也要标 DELIVERED，否则下一轮还会取到它",
                List.of("markDelivered:5"), outbox.writes);
    }

    @Test
    public void unroutableUserIsPermanentFailure() {
        OutboxMail row = mail(6L, NOW - 1000, NOW + 1000);
        FakeOutbox outbox = new FakeOutbox().pending(row);
        FakeShards shards = new FakeShards().unroutable();

        MailOutboxDeliverer.DeliverReport report =
                new MailOutboxDeliverer(outbox, shards, 500, true).deliver(NOW, 200);

        assertEquals(1, report.failed());
        assertEquals(0, report.retryable());
        assertEquals(List.of("markFailed:6"), outbox.writes);
    }

    @Test
    public void insertFailureKeepsRowPendingForRetry() {
        OutboxMail row = mail(7L, NOW - 1000, NOW + 1000);
        FakeOutbox outbox = new FakeOutbox().pending(row);
        FakeShards shards = new FakeShards().failInsert(new IllegalStateException("连接超时"));

        MailOutboxDeliverer.DeliverReport report =
                new MailOutboxDeliverer(outbox, shards, 500, true).deliver(NOW, 200);

        assertEquals(1, report.retryable());
        assertEquals(0, report.failed());
        assertEquals("插入失败不该继续删老邮件", List.of("insert"), shards.calls);
        assertEquals(List.of("recordAttempt:7"), outbox.writes);
    }

    @Test
    public void pruneFailureDoesNotMakeDeliveredRowRetryable() {
        OutboxMail row = mail(8L, NOW - 1000, NOW + 1000);
        FakeOutbox outbox = new FakeOutbox().pending(row);
        FakeShards shards = new FakeShards().total(500).deletable(3)
                .failPrune(new IllegalStateException("连接超时"));

        MailOutboxDeliverer.DeliverReport report =
                new MailOutboxDeliverer(outbox, shards, 500, true).deliver(NOW, 200);

        assertEquals("邮件已经投出去了，不能因为腾地方失败就重投", 1, report.delivered());
        assertEquals(0, report.retryable());
        assertTrue("报告要说明腾地方失败：" + report.outcomes().get(0).detail(),
                report.outcomes().get(0).detail().contains("腾地方失败"));
        assertEquals(List.of("markDelivered:8"), outbox.writes);
    }

    @Test
    public void dryRunWritesNothing() {
        OutboxMail row = mail(9L, NOW - 1000, NOW + 1000);
        FakeOutbox outbox = new FakeOutbox().pending(row);
        FakeShards shards = new FakeShards().total(500).deletable(2);

        MailOutboxDeliverer.DeliverReport report =
                new MailOutboxDeliverer(outbox, shards, 500, false).deliver(NOW, 200);

        assertTrue("dry-run 不能写 outbox：" + outbox.writes, outbox.writes.isEmpty());
        assertFalse("dry-run 不能插入", shards.calls.contains("insert"));
        assertFalse("dry-run 不能删邮件", shards.calls.stream().anyMatch(c -> c.startsWith("prune")));
        assertEquals("WOULD_DELIVER", report.outcomes().get(0).action());
        assertTrue("要预告会删几封：" + report.outcomes().get(0).detail(),
                report.outcomes().get(0).detail().contains("将删最早的 1 封"));
    }

    // ------------------------------------------------------------------ 撤回同步

    @Test
    public void deliveredAndWithdrawnRowIsSyncedToShard() {
        OutboxMail row = withdrawnMail(10L);
        FakeOutbox outbox = new FakeOutbox().withdrawn(row);
        FakeShards shards = new FakeShards();

        MailOutboxDeliverer.WithdrawReport report =
                new MailOutboxDeliverer(outbox, shards, 500, true).syncWithdrawals(NOW, 200);

        assertEquals(1, report.withdrawn());
        assertEquals(List.of("withdraw"), shards.calls);
        assertEquals(List.of("markWithdrawn:10"), outbox.writes);
    }

    @Test
    public void alreadyClaimedWithdrawalIsStillClosedInOutbox() {
        OutboxMail row = withdrawnMail(11L);
        FakeOutbox outbox = new FakeOutbox().withdrawn(row);
        FakeShards shards = new FakeShards().withdrawAffects(0);

        MailOutboxDeliverer.WithdrawReport report =
                new MailOutboxDeliverer(outbox, shards, 500, true).syncWithdrawals(NOW, 200);

        assertEquals(0, report.withdrawn());
        assertEquals(1, report.alreadyClaimed());
        assertEquals("撤回无意义也要在 outbox 收口，否则每轮都会重扫它",
                List.of("markWithdrawn:11"), outbox.writes);
    }

    @Test
    public void withdrawSyncFailureLeavesRowForNextRound() {
        OutboxMail row = withdrawnMail(12L);
        FakeOutbox outbox = new FakeOutbox().withdrawn(row);
        FakeShards shards = new FakeShards().failWithdraw(new IllegalStateException("连接超时"));

        MailOutboxDeliverer.WithdrawReport report =
                new MailOutboxDeliverer(outbox, shards, 500, true).syncWithdrawals(NOW, 200);

        assertEquals(1, report.failed());
        assertEquals("同步失败不能标 WITHDRAWN（下一轮会重扫它）", List.of(), outbox.writes);
    }

    // ------------------------------------------------------------------ 参数

    @Test
    public void optionsRequireBothDatabaseConfigs() {
        try {
            MailOutboxDeliverMain.Options.parse(new String[] {"--resource-db=resource.properties"});
            fail("缺 --gm-db 必须报错");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("--gm-db"));
        }
        try {
            MailOutboxDeliverMain.Options.parse(new String[] {"--gm-db=gm.properties"});
            fail("缺 --resource-db 必须报错（没有路由表就只能连 GM 库）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("--resource-db"));
        }
        MailOutboxDeliverMain.Options defaults = MailOutboxDeliverMain.Options.parse(
                new String[] {"--gm-db=gm.properties", "--resource-db=resource.properties"});
        assertEquals(MailOutboxDeliverMain.DEFAULT_LIMIT, defaults.limit());
        assertEquals(MailOutboxDeliverMain.DEFAULT_MAILBOX_LIMIT, defaults.mailboxLimit());
        assertFalse("缺省必须是 dry-run", defaults.apply());
    }

    // ------------------------------------------------------------------ 夹具

    /** 一行待投递的受理记录：userId=180000001（区号 18，序号 1）。 */
    private static OutboxMail mail(long outboxId, long createdAtMs, long expireAtMs) {
        return new OutboxMail(outboxId, USER, MailType.ACTIVITY, "标题", "正文", List.of(),
                "gm", "REASON", createdAtMs, expireAtMs, null, "PENDING", 0, null, null);
    }

    private static OutboxMail withdrawnMail(long outboxId) {
        return new OutboxMail(outboxId, USER, MailType.ACTIVITY, "标题", "正文", List.of(),
                "gm", "REASON", NOW - 1000, NOW + 1000, NOW - 500, "DELIVERED", 1, NOW - 900L, null);
    }

    private static final class FakeOutbox implements MailOutboxStore {

        final List<String> writes = new ArrayList<>();
        private final List<OutboxMail> pending = new ArrayList<>();
        private final List<OutboxMail> withdrawn = new ArrayList<>();

        FakeOutbox pending(OutboxMail row) {
            pending.add(row);
            return this;
        }

        FakeOutbox withdrawn(OutboxMail row) {
            withdrawn.add(row);
            return this;
        }

        @Override
        public void insert(long outboxId, MailDraft draft) {
            writes.add("insert");
        }

        @Override
        public Optional<OutboxMail> find(long outboxId) {
            return Optional.empty();
        }

        @Override
        public List<OutboxMail> listVisible(long userId, long nowMs, int limit) {
            return List.of();
        }

        @Override
        public boolean withdraw(long outboxId, long nowMs) {
            writes.add("withdraw:" + outboxId);
            return true;
        }

        @Override
        public List<OutboxMail> pending(int limit) {
            return new ArrayList<>(pending);
        }

        @Override
        public List<OutboxMail> deliveredAndWithdrawn(int limit) {
            return new ArrayList<>(withdrawn);
        }

        @Override
        public void markDelivered(long outboxId, long nowMs) {
            writes.add("markDelivered:" + outboxId);
        }

        @Override
        public void markFailed(long outboxId, String error) {
            writes.add("markFailed:" + outboxId);
        }

        @Override
        public void recordAttempt(long outboxId, String error) {
            writes.add("recordAttempt:" + outboxId);
        }

        @Override
        public void markWithdrawn(long outboxId, long nowMs) {
            writes.add("markWithdrawn:" + outboxId);
        }
    }

    private static final class FakeShards implements MailShardGateway {

        final List<String> calls = new ArrayList<>();
        private long total;
        private long deletable;
        private int pruned;
        private boolean insertAffects = true;
        private boolean withdrawAffects = true;
        private boolean unroutable;
        private RuntimeException insertFailure;
        private RuntimeException pruneFailure;
        private RuntimeException withdrawFailure;

        FakeShards total(long value) {
            this.total = value;
            return this;
        }

        FakeShards deletable(long value) {
            this.deletable = value;
            return this;
        }

        FakeShards pruned(int value) {
            this.pruned = value;
            return this;
        }

        FakeShards insertAffects(int affected) {
            this.insertAffects = affected > 0;
            return this;
        }

        FakeShards withdrawAffects(int affected) {
            this.withdrawAffects = affected > 0;
            return this;
        }

        FakeShards unroutable() {
            this.unroutable = true;
            return this;
        }

        FakeShards failInsert(RuntimeException failure) {
            this.insertFailure = failure;
            return this;
        }

        FakeShards failPrune(RuntimeException failure) {
            this.pruneFailure = failure;
            return this;
        }

        FakeShards failWithdraw(RuntimeException failure) {
            this.withdrawFailure = failure;
            return this;
        }

        @Override
        public MailRoute routeOf(long userId) {
            if (unroutable) {
                throw new UnroutableUserException(userId, new IllegalArgumentException("不是十进制区号编码"));
            }
            return new MailRoute(18, "user_z18", "user_z18", "rds001");
        }

        @Override
        public long countMails(long userId) {
            calls.add("countMails");
            return total;
        }

        @Override
        public long countDeletable(long userId) {
            calls.add("countDeletable");
            return deletable;
        }

        @Override
        public int pruneToLimit(long userId, int limit, Long excludeOutboxId) {
            calls.add("prune:" + limit + ":" + excludeOutboxId);
            if (pruneFailure != null) {
                throw pruneFailure;
            }
            return pruned;
        }

        @Override
        public boolean insertFromOutbox(OutboxMail row) {
            calls.add("insert");
            if (insertFailure != null) {
                throw insertFailure;
            }
            return insertAffects;
        }

        @Override
        public boolean withdrawByOutbox(long userId, long outboxId, long withdrawnAtMs) {
            calls.add("withdraw");
            if (withdrawFailure != null) {
                throw withdrawFailure;
            }
            return withdrawAffects;
        }
    }
}
