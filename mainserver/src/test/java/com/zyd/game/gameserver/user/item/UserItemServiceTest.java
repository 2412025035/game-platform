package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.Test;

import com.zyd.game.gameserver.peer.PeerMailDeliverOperation;
import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemCatalog;
import com.zyd.game.misc.item.ItemChangeReason;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemGrantPlan;
import com.zyd.game.misc.item.ItemOverflowPolicy;
import com.zyd.game.misc.item.ItemOverflowRule;
import com.zyd.game.misc.item.ItemRef;
import com.zyd.game.misc.item.ItemResult;
import com.zyd.game.misc.item.ItemStorageMode;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.item.SimpleItemCatalog;
import com.zyd.game.misc.mail.MailDraft;

/**
 * {@link UserItemService} 的口径：<b>校验失败一个字节都不写、上限不可绕过、不足不可扣成负数</b>。
 *
 * <h2>为什么用假存储而不是真库</h2>
 * 这些断言都是「服务层有没有在写之前拦住」，与 SQL 无关。真库用例只验 SQL 形状
 * （同包的 {@code ItemSnapshotSourceTest}，缺省因无 {@code -Dplatform.db.properties} 而跳过），
 * 两者混在一起会让失败原因难分。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code ItemGrantPlanner} 的截断改成「照发」→ {@link #grantClampsAtMax()} 红（余额会超出上限）；
 * 把 {@code reject} 当成截断 → {@link #rejectPolicySkipsThatItemOnly()} 红；
 * 把「跳过这一件」改成「整单失败」→ {@link #mailPolicySkipsThatItemOnly()} 红（合法项被连坐）；
 * 把「先校验后执行」改成边校验边写 → {@link #secondItemUndefinedWritesNothing()} 红。
 */
public class UserItemServiceTest {

    /** 进程内假存储：记录所有写调用，便于断言「一个字节都没写」。 */
    private static final class FakeStore implements ItemStore {

        private final Map<String, Long> amounts = new LinkedHashMap<>();

        private final List<String> writes = new java.util.ArrayList<>();

        @Override
        public Map<Integer, Long> read(long userId, ItemType type) {
            Map<Integer, Long> result = new LinkedHashMap<>();
            for (Map.Entry<String, Long> entry : amounts.entrySet()) {
                String[] parts = entry.getKey().split("\\|");
                if (Long.parseLong(parts[0]) == userId && parts[1].equals(type.storageName())) {
                    result.put(Integer.parseInt(parts[2]), entry.getValue());
                }
            }
            return result;
        }

        @Override
        public void add(long userId, ItemType type, int defineId, long amount) {
            writes.add("add " + type.storageName() + ":" + defineId + "x" + amount);
            String key = key(userId, type, defineId);
            amounts.merge(key, amount, Long::sum);
        }

        @Override
        public boolean subtract(long userId, ItemType type, int defineId, long amount) {
            writes.add("subtract " + type.storageName() + ":" + defineId + "x" + amount);
            String key = key(userId, type, defineId);
            Long current = amounts.get(key);
            if (current == null || current < amount) {
                return false;
            }
            amounts.put(key, current - amount);
            return true;
        }

        private static String key(long userId, ItemType type, int defineId) {
            return userId + "|" + type.storageName() + "|" + defineId;
        }

        long amount(long userId, ItemType type, int defineId) {
            return amounts.getOrDefault(key(userId, type, defineId), 0L);
        }
    }

    /** 进程内假审计：只收集「写了哪些行、哪些溢出」，用来断言溢出必留记录。 */
    private static final class FakeAudit implements ItemAuditStore {

        private final List<String> rows = new java.util.ArrayList<>();

        private final List<String> overflows = new java.util.ArrayList<>();

        private final List<String> overflowOnly = new java.util.ArrayList<>();

        @Override
        public void record(ItemCommand command) {
            for (ItemCommand.Delta delta : command.deltas()) {
                rows.add(delta.type().storageName() + ":" + delta.defineId() + "x" + delta.delta());
            }
        }

        @Override
        public void record(ItemCommand command, List<ItemGrantPlan> plans) {
            record(command);
            collect(plans);
        }

        @Override
        public void recordOverflow(String commandId, long userId, String payloadDigest, String reason,
                                   List<ItemGrantPlan> plans) {
            overflowOnly.add(commandId);
            collect(plans);
        }

        private void collect(List<ItemGrantPlan> plans) {
            for (ItemGrantPlan plan : plans) {
                overflows.add(plan.summary());
            }
        }
    }

    /** 进程内假投递口：只记录「投了几封、用什么键」，用来断言转邮件的形态。 */
    private static final class FakeMailDrop implements PeerMailDeliverOperation.Delivery {

        private final List<String> sourceCommandIds = new java.util.ArrayList<>();

        private final List<MailDraft> drafts = new java.util.ArrayList<>();

        /** 模拟「这条命令之前已投递过」：投递口返回空，邮件不重复入箱。 */
        private boolean alreadyDelivered;

        /** 模拟投递失败：余额还没写，调用方应看到「结果未知」。 */
        private boolean failing;

        @Override
        public Optional<Long> deliver(String sourceCommandId, MailDraft draft) {
            if (failing) {
                throw new IllegalStateException("邮箱写失败（模拟）");
            }
            if (alreadyDelivered) {
                return Optional.empty();
            }
            sourceCommandIds.add(sourceCommandId);
            drafts.add(draft);
            return Optional.of((long) drafts.size());
        }
    }

    private final SimpleItemCatalog catalog = SimpleItemCatalog.of(
            ItemDefine.unlimited(ItemType.CURRENCY, 1),
            ItemDefine.unlimited(ItemType.PROP, 101),
            new ItemDefine(ItemType.PROP, 102, 10L, true),
            new ItemDefine(ItemType.PROP, 103, 0L, false),
            new ItemDefine(ItemType.PROP, 104, 10L, true, ItemStorageMode.ROW, ItemOverflowRule.REJECT),
            new ItemDefine(ItemType.PROP, 105, 10L, true, ItemStorageMode.ROW,
                    new ItemOverflowRule(ItemOverflowPolicy.CONVERT, new ItemRef(ItemType.CURRENCY, 1), 10L)),
            new ItemDefine(ItemType.PROP, 106, 10L, true, ItemStorageMode.ROW, ItemOverflowRule.MAIL));

    @Test
    public void grantAddsAmount() {
        FakeStore store = new FakeStore();
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.CURRENCY, 1, 500), Item.of(ItemType.PROP, 101, 2))));

        assertEquals(ItemResult.SUCCESS, result);
        assertEquals(500L, store.amount(7L, ItemType.CURRENCY, 1));
        assertEquals(2L, store.amount(7L, ItemType.PROP, 101));
    }

    @Test
    public void unknownDefineWritesNothing() {
        FakeStore store = new FakeStore();
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.PROP, 999, 1))));

        assertEquals(ItemResult.DEFINE_NOT_EXIST, result);
        assertTrue("定义不存在时不能有任何写调用：" + store.writes, store.writes.isEmpty());
    }

    @Test
    public void secondItemUndefinedWritesNothing() {
        FakeStore store = new FakeStore();
        UserItemService service = new UserItemService(catalog, store);

        // 第一个合法、第二个未定义：这正是「边校验边写」会留下半成功的场景。
        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.CURRENCY, 1, 500), Item.of(ItemType.PROP, 999, 1))));

        assertEquals(ItemResult.DEFINE_NOT_EXIST, result);
        assertTrue("先校验后执行：第一个也不该写：" + store.writes, store.writes.isEmpty());
        assertEquals(0L, store.amount(7L, ItemType.CURRENCY, 1));
    }

    @Test
    public void disabledDefineIsRejected() {
        FakeStore store = new FakeStore();
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.PROP, 103, 1))));

        assertEquals(ItemResult.DEFINE_DISABLED, result);
        assertTrue(store.writes.isEmpty());
    }

    /** 默认策略是 {@code clamp}：超上限的部分截断丢弃，能塞进去的照发，命令仍算成功。 */
    @Test
    public void grantClampsAtMax() {
        FakeStore store = new FakeStore();
        store.add(7L, ItemType.PROP, 102, 8L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.PROP, 102, 3))));

        assertEquals("8 + 3 > 上限 10：截断到 2，命令仍算成功", ItemResult.SUCCESS, result);
        assertEquals("只写能塞进去的那一次（2 个）：" + store.writes, 1, store.writes.size());
        assertEquals(10L, store.amount(7L, ItemType.PROP, 102));
    }

    @Test
    public void sameItemRepeatedInOneBatchIsMergedForLimitCheck() {
        FakeStore store = new FakeStore();
        store.add(7L, ItemType.PROP, 102, 8L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store);

        // 两笔 2 合起来是 4：8 + 4 = 12 超限。合并之后只该发 2 个，不合并会发 4 个（超到 12）。
        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.PROP, 102, 2), Item.of(ItemType.PROP, 102, 2))));

        assertEquals(ItemResult.SUCCESS, result);
        assertEquals("合并后才算得出只该发 2 个", 10L, store.amount(7L, ItemType.PROP, 102));
        assertEquals("同一物品只写一次：" + store.writes, 1, store.writes.size());
    }

    /** {@code reject}：只拒收这一件 —— 同一命令里的其它物品照常发放（§4.2 约束 2）。 */
    @Test
    public void rejectPolicySkipsThatItemOnly() {
        FakeStore store = new FakeStore();
        store.add(7L, ItemType.PROP, 104, 8L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.PROP, 101, 5), Item.of(ItemType.PROP, 104, 3))));

        assertEquals("被拒的那件不影响整条命令", ItemResult.SUCCESS, result);
        assertEquals("合法的那项照常写", 5L, store.amount(7L, ItemType.PROP, 101));
        assertEquals("超上限的那项一个都不写", 8L, store.amount(7L, ItemType.PROP, 104));
        assertEquals("只写合法的那一项：" + store.writes, 1, store.writes.size());
    }

    /**
     * {@code mail}：写路径还没有邮件投递口，这一件按「宁可不发」跳过。
     *
     * <p>配置要求转邮件时，<b>宁可不发也不静默截断</b>：截断之后玩家既没到账、邮箱里也没有，
     * 那是「该发的东西不见了」，比「这次没发」更难解释。跳过只影响这一件，
     * 同一命令里的其它物品照常发放 —— 整单失败是最差的结果。
     */
    @Test
    public void mailPolicySkipsThatItemOnly() {
        FakeStore store = new FakeStore();
        store.add(7L, ItemType.PROP, 106, 8L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.PROP, 106, 3), Item.of(ItemType.PROP, 101, 5))));

        assertEquals("有能落地的项，命令就算成功", ItemResult.SUCCESS, result);
        assertEquals("要求转邮件的那件不发（也不静默截断）", 8L, store.amount(7L, ItemType.PROP, 106));
        assertEquals("同一命令里的其它物品照常写", 5L, store.amount(7L, ItemType.PROP, 101));
        assertEquals("只写合法的那一项：" + store.writes, 1, store.writes.size());
    }

    /** {@code mail} 但没超上限：没有要投递的溢出，照常发放 —— 否则勾了这一列的物品永远发不出去。 */
    @Test
    public void mailPolicyGrantsWhenNothingOverflows() {
        FakeStore store = new FakeStore();
        store.add(7L, ItemType.PROP, 106, 5L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.PROP, 106, 3))));

        assertEquals(ItemResult.SUCCESS, result);
        assertEquals(8L, store.amount(7L, ItemType.PROP, 106));
    }

    /** 只有要求转邮件的那一件时：一件都没落地 → {@code EXCEED_LIMIT}（邮件附件留在箱子里稍后再领）。 */
    @Test
    public void mailPolicyAloneReportsExceedLimit() {
        FakeStore store = new FakeStore();
        store.add(7L, ItemType.PROP, 106, 8L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.PROP, 106, 3))));

        assertEquals(ItemResult.EXCEED_LIMIT, result);
        assertTrue(store.writes.isEmpty());
        assertEquals(8L, store.amount(7L, ItemType.PROP, 106));
    }

    /** {@code convert}：溢出按比例折算成目标物品，凑不满一份的余数丢弃。 */
    @Test
    public void convertPolicyConvertsOverflow() {
        FakeStore store = new FakeStore();
        store.add(7L, ItemType.PROP, 105, 8L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store);

        // 应发 25：实发 2（补满 10），溢出 23 → 折算 2 个 currency:1（余 3 凑不满一份）。
        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.PROP, 105, 25))));

        assertEquals(ItemResult.SUCCESS, result);
        assertEquals(10L, store.amount(7L, ItemType.PROP, 105));
        assertEquals("23 / 10 = 2 个", 2L, store.amount(7L, ItemType.CURRENCY, 1));
    }

    /** 截断必须留记录：它不是「什么都没发生」，而是「应发 3、实发 2、溢出 1」。 */
    @Test
    public void clampOverflowIsRecorded() {
        FakeStore store = new FakeStore();
        FakeAudit audit = new FakeAudit();
        store.add(7L, ItemType.PROP, 102, 8L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store, audit, null);

        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.PROP, 102, 3))));

        assertEquals(ItemResult.SUCCESS, result);
        assertEquals("这条命令一个审计物品都没有：溢出单独成行（走 recordOverflow）",
                1, audit.overflowOnly.size());
        assertEquals(List.of("prop:102 requested=3 granted=2 overflow=1 policy=clamp"),
                audit.overflows);
        assertTrue("形态 R 的溢出没有普通流水行可合并：" + audit.rows, audit.rows.isEmpty());
    }

    /** {@code reject} 是终局结论：同一命令里别的物品照常发放，被拒的那件同样要留记录。 */
    @Test
    public void rejectOverflowIsRecordedWhenAnotherItemLands() {
        FakeStore store = new FakeStore();
        FakeAudit audit = new FakeAudit();
        store.add(7L, ItemType.PROP, 104, 8L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store, audit, null);

        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.PROP, 101, 5), Item.of(ItemType.PROP, 104, 3))));

        assertEquals(ItemResult.SUCCESS, result);
        assertEquals(1, audit.overflows.size());
        String recorded = audit.overflows.get(0);
        assertTrue("被拒的那件要记成「应发 3、实发 0、溢出 3」：" + recorded,
                recorded.contains("prop:104 requested=3 granted=0 overflow=3 policy=reject"));
    }

    /** {@code convert} 的余数凑不满一份，同样要留记录 —— 否则「剩下的 3 去哪了」无从回答。 */
    @Test
    public void convertRemainderIsRecorded() {
        FakeStore store = new FakeStore();
        FakeAudit audit = new FakeAudit();
        store.add(7L, ItemType.PROP, 105, 8L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store, audit, null);

        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.PROP, 105, 25))));

        assertEquals(ItemResult.SUCCESS, result);
        assertEquals(1, audit.overflows.size());
        String recorded = audit.overflows.get(0);
        assertTrue("应记「应发 25、实发 2、溢出 23」：" + recorded,
                recorded.contains("prop:105 requested=25 granted=2 overflow=23 policy=convert"));
        assertTrue("折算余数 3 也要留痕：" + recorded, recorded.contains("remainder=3"));
    }

    /** 一件都没落地（只有要求转邮件的那件）：不记流水 —— 命令记录同样不写，重放会重新求值。 */
    @Test
    public void nothingLandedRecordsNothing() {
        FakeStore store = new FakeStore();
        FakeAudit audit = new FakeAudit();
        store.add(7L, ItemType.PROP, 106, 8L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store, audit, null);

        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.PROP, 106, 3))));

        assertEquals(ItemResult.EXCEED_LIMIT, result);
        assertTrue("一件都没落地就不该有流水：" + audit.rows, audit.rows.isEmpty());
        assertTrue("也不该有溢出记录：" + audit.overflows, audit.overflows.isEmpty());
        assertTrue(audit.overflowOnly.isEmpty());
    }

    /** {@code mail} 策略：实发部分进余额，溢出部分投进邮箱 —— 该发的没发到，玩家也能在邮箱领到。 */
    @Test
    public void mailPolicyDeliversOverflowIntoMailbox() {
        FakeStore store = new FakeStore();
        FakeAudit audit = new FakeAudit();
        FakeMailDrop mail = new FakeMailDrop();
        store.add(7L, ItemType.PROP, 106, 8L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store, audit, null,
                () -> Optional.of(mail));

        ItemResult result = service.grant(ItemChangeContext.of(7L, ItemChangeReason.GM_GRANT,
                "cmd-mail-1", List.of(Item.of(ItemType.PROP, 106, 3))));

        assertEquals(ItemResult.SUCCESS, result);
        assertEquals("实发 2 进余额", 10L, store.amount(7L, ItemType.PROP, 106));
        assertEquals("溢出 1 必须投递，否则就是静默丢东西", 1, mail.drafts.size());
        assertEquals("投递键就是命令身份：重放靠它判重", "cmd-mail-1", mail.sourceCommandIds.get(0));
        MailDraft draft = mail.drafts.get(0);
        assertEquals(7L, draft.userId());
        assertEquals(1, draft.attachments().size());
        assertEquals("prop", draft.attachments().get(0).type());
        assertEquals(106, draft.attachments().get(0).defineId());
        assertEquals(1L, draft.attachments().get(0).amount());
        assertEquals("东西确实进了邮箱，记 policy=mail 是真账",
                List.of("prop:106 requested=3 granted=2 overflow=1 policy=mail mailed=1"),
                audit.overflows);
    }

    /** 一条命令里两件都要转邮件：只投一封（唯一键是命令身份，两封会有一封被当重复丢掉）。 */
    @Test
    public void oneMailPerCommand() {
        FakeStore store = new FakeStore();
        FakeMailDrop mail = new FakeMailDrop();
        store.add(7L, ItemType.PROP, 106, 9L);
        store.add(7L, ItemType.PROP, 104, 10L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store, null, null,
                () -> Optional.of(mail));

        ItemResult result = service.grant(ItemChangeContext.of(7L, ItemChangeReason.GM_GRANT,
                "cmd-mail-2", List.of(Item.of(ItemType.PROP, 106, 5), Item.of(ItemType.PROP, 101, 1))));

        assertEquals(ItemResult.SUCCESS, result);
        assertEquals(1, mail.drafts.size());
        assertEquals(1, mail.drafts.get(0).attachments().size());
        assertEquals("实发 1（补满 10）、溢出 4 进邮箱", 4L,
                mail.drafts.get(0).attachments().get(0).amount());
    }

    /** 投递口命中判重（同命令之前投过）：回 {@code SUCCESS} 而不是「什么都没发」。 */
    @Test
    public void idempotentMailHitIsStillSuccess() {
        FakeStore store = new FakeStore();
        FakeMailDrop mail = new FakeMailDrop();
        mail.alreadyDelivered = true;
        store.add(7L, ItemType.PROP, 106, 10L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store, null, null,
                () -> Optional.of(mail));

        ItemResult result = service.grant(ItemChangeContext.of(7L, ItemChangeReason.GM_GRANT,
                "cmd-mail-3", List.of(Item.of(ItemType.PROP, 106, 5))));

        assertEquals(ItemResult.SUCCESS, result);
        assertTrue("上限已满、实发 0，但溢出进了邮箱（此前那次）", store.writes.isEmpty());
    }

    /** 投递失败：余额<b>一个字节都不写</b>，异常抛给调用方按原命令重试（判重会闭合）。 */
    @Test
    public void mailDeliveryFailureWritesNothing() {
        FakeStore store = new FakeStore();
        FakeMailDrop mail = new FakeMailDrop();
        mail.failing = true;
        store.add(7L, ItemType.PROP, 106, 8L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store, null, null,
                () -> Optional.of(mail));

        try {
            service.grant(ItemChangeContext.of(7L, ItemChangeReason.GM_GRANT, "cmd-mail-4",
                    List.of(Item.of(ItemType.PROP, 106, 3))));
            fail("投递失败必须抛出去：折成「成功但邮件没发」等于丢东西");
        } catch (IllegalStateException expected) {
            assertTrue("余额还没写：" + store.writes, store.writes.isEmpty());
        }
    }

    /** 邮件领取（{@code MAIL_CLAIM}）不再转邮件：附件留在原邮件里，等上限腾出来再领。 */
    @Test
    public void mailClaimDoesNotReMailOverflow() {
        FakeStore store = new FakeStore();
        FakeMailDrop mail = new FakeMailDrop();
        store.add(7L, ItemType.PROP, 106, 8L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store, null, null,
                () -> Optional.of(mail));

        ItemResult result = service.grant(ItemChangeContext.of(7L, ItemChangeReason.MAIL_CLAIM,
                "mail:7:12", List.of(Item.of(ItemType.PROP, 106, 3))));

        assertEquals(ItemResult.EXCEED_LIMIT, result);
        assertTrue("领取时再转邮件只是把附件在邮箱里挪来挪去", mail.drafts.isEmpty());
        assertTrue(store.writes.isEmpty());
    }

    /** 上限已满时截断算出的实发是 0：回 {@code EXCEED_LIMIT}，让邮件附件留在箱子里「稍后再领」。 */
    @Test
    public void clampWhenAlreadyFullReportsExceedLimit() {
        FakeStore store = new FakeStore();
        store.add(7L, ItemType.PROP, 102, 10L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.PROP, 102, 5))));

        assertEquals(ItemResult.EXCEED_LIMIT, result);
        assertTrue(store.writes.isEmpty());
    }

    @Test
    public void grantAllowsExactlyAtMax() {
        FakeStore store = new FakeStore();
        store.add(7L, ItemType.PROP, 102, 8L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.PROP, 102, 2))));

        assertEquals(ItemResult.SUCCESS, result);
        assertEquals("正好到上限是允许的（> 才拒绝）", 10L, store.amount(7L, ItemType.PROP, 102));
    }

    @Test
    public void reduceSubtracts() {
        FakeStore store = new FakeStore();
        store.add(7L, ItemType.CURRENCY, 1, 100L);
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.reduce(ItemChangeContext.ofGenerated(7L, ItemChangeReason.CONSUME,
                List.of(Item.of(ItemType.CURRENCY, 1, 30))));

        assertEquals(ItemResult.SUCCESS, result);
        assertEquals(70L, store.amount(7L, ItemType.CURRENCY, 1));
    }

    @Test
    public void reduceRejectsWhenNotEnoughAndWritesNothing() {
        FakeStore store = new FakeStore();
        store.add(7L, ItemType.CURRENCY, 1, 100L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.reduce(ItemChangeContext.ofGenerated(7L, ItemChangeReason.CONSUME,
                List.of(Item.of(ItemType.CURRENCY, 1, 30), Item.of(ItemType.CURRENCY, 1, 80))));

        assertEquals("合并后 110 > 100：不足", ItemResult.NOT_ENOUGH, result);
        assertTrue("校验失败一个字节都不写：" + store.writes, store.writes.isEmpty());
        assertEquals(100L, store.amount(7L, ItemType.CURRENCY, 1));
    }

    @Test
    public void transferMovesAmount() {
        FakeStore store = new FakeStore();
        store.add(7L, ItemType.CURRENCY, 1, 100L);
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.transfer(7L, 8L,
                ItemChangeContext.ofGenerated(7L, ItemChangeReason.TRANSFER, List.of(Item.of(ItemType.CURRENCY, 1, 40))),
                ItemChangeContext.ofGenerated(8L, ItemChangeReason.TRANSFER, List.of(Item.of(ItemType.CURRENCY, 1, 40))));

        assertEquals(ItemResult.SUCCESS, result);
        assertEquals(60L, store.amount(7L, ItemType.CURRENCY, 1));
        assertEquals(40L, store.amount(8L, ItemType.CURRENCY, 1));
    }

    @Test
    public void transferRejectsWhenSourceNotEnough() {
        FakeStore store = new FakeStore();
        store.add(7L, ItemType.CURRENCY, 1, 10L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.transfer(7L, 8L,
                ItemChangeContext.ofGenerated(7L, ItemChangeReason.TRANSFER, List.of(Item.of(ItemType.CURRENCY, 1, 40))),
                ItemChangeContext.ofGenerated(8L, ItemChangeReason.TRANSFER, List.of(Item.of(ItemType.CURRENCY, 1, 40))));

        assertEquals(ItemResult.NOT_ENOUGH, result);
        assertTrue("来源不足时目标也不该收到：" + store.writes, store.writes.isEmpty());
        assertEquals(0L, store.amount(8L, ItemType.CURRENCY, 1));
    }

    @Test
    public void transferToSelfIsRejected() {
        FakeStore store = new FakeStore();
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.transfer(7L, 7L,
                ItemChangeContext.ofGenerated(7L, ItemChangeReason.TRANSFER, List.of(Item.of(ItemType.CURRENCY, 1, 1))),
                ItemChangeContext.ofGenerated(7L, ItemChangeReason.TRANSFER, List.of(Item.of(ItemType.CURRENCY, 1, 1))));

        assertEquals(ItemResult.PARAM_ERROR, result);
        assertTrue(store.writes.isEmpty());
    }

    @Test
    public void holdingsGroupsByType() {
        FakeStore store = new FakeStore();
        store.add(7L, ItemType.CURRENCY, 1, 100L);
        store.add(7L, ItemType.PROP, 101, 3L);
        UserItemService service = new UserItemService(catalog, store);

        Map<ItemType, Map<Integer, Long>> holdings = service.holdings(7L);

        assertEquals("两种类型都要有（没有行时是空表，不是 null）", 2, holdings.size());
        assertEquals(100L, holdings.get(ItemType.CURRENCY).get(1).longValue());
        assertEquals(3L, holdings.get(ItemType.PROP).get(101).longValue());
        assertTrue("别人不会混进来", service.holdings(8L).get(ItemType.CURRENCY).isEmpty());
    }

    @Test
    public void holdingsRejectsNonPositiveUserId() {
        UserItemService service = new UserItemService(catalog, new FakeStore());
        try {
            service.holdings(0L);
            fail("userId 必须为正");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("userId"));
        }
    }

    @Test
    public void contextCannotBeExecutedTwice() {
        FakeStore store = new FakeStore();
        UserItemService service = new UserItemService(catalog, store);
        ItemChangeContext context = ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.CURRENCY, 1, 1)));

        assertEquals(ItemResult.SUCCESS, service.grant(context));
        try {
            service.grant(context);
            fail("同一个上下文不能执行两次（否则一次请求会发两遍）");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("校验"));
        }
        assertEquals(1L, store.amount(7L, ItemType.CURRENCY, 1));
    }

    @Test
    public void invalidContextIsRejectedAtConstruction() {
        try {
            ItemChangeContext.ofGenerated(0L, ItemChangeReason.GM_GRANT, List.of(Item.of(ItemType.CURRENCY, 1, 1)));
            fail("userId 必须为正");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("userId"));
        }
        try {
            ItemChangeContext.ofGenerated(7L, "gm_grant", List.of(Item.of(ItemType.CURRENCY, 1, 1)));
            fail("原因必须是大写下划线（小写会让统计口径分裂）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("大写"));
        }
        try {
            ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT, List.of());
            fail("空变更没有意义");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("至少"));
        }
    }

    @Test
    public void changeSetIdMustComeFromCaller() {
        List<Item> items = List.of(Item.of(ItemType.CURRENCY, 1, 1));
        for (String bad : new String[] {null, "", "   "}) {
            try {
                ItemChangeContext.of(7L, ItemChangeReason.GM_GRANT, bad, items);
                fail("服务端不能自己造命令身份：给了「" + bad + "」也照样执行 = 重试变新命令");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("changeSetId 必须由调用方给出"));
            }
        }
    }

    @Test
    public void changeSetIdFormIsChecked() {
        List<Item> items = List.of(Item.of(ItemType.CURRENCY, 1, 1));
        for (String bad : new String[] {"cmd 1", "cmd/1", "命令1", "a".repeat(65)}) {
            try {
                ItemChangeContext.of(7L, ItemChangeReason.GM_GRANT, bad, items);
                fail("非法形态必须拒绝：「" + bad + "」");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("[A-Za-z0-9._:-]"));
            }
        }
        // 合法形态：UUID / 业务单号 / 环境:用户:单号 复合形态都要能过
        for (String good : new String[] {"550e8400-e29b-41d4-a716-446655440000", "GM20261126001",
                "prod:10086:ORDER_9527", "a".repeat(64)}) {
            assertEquals(good, ItemChangeContext.of(7L, ItemChangeReason.GM_GRANT, good, items).changeSetId());
        }
    }

    @Test
    public void itemAmountMustBePositive() {
        try {
            Item.of(ItemType.CURRENCY, 1, 0);
            fail("数量必须为正（要减少走 reduce）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("reduce"));
        }
    }

    @Test
    public void itemTypeStorageNameRoundTrips() {
        for (ItemType type : ItemType.values()) {
            assertEquals(type, ItemType.ofStorageName(type.storageName()));
        }
        try {
            ItemType.ofStorageName("unknown");
            fail("未知类型必须抛（数据写坏时要响）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("unknown"));
        }
    }

    @Test
    public void duplicateDefineInCatalogIsRejected() {
        try {
            SimpleItemCatalog.of(ItemDefine.unlimited(ItemType.PROP, 1),
                    ItemDefine.unlimited(ItemType.PROP, 1));
            fail("同一个定义 id 配两次：谁生效取决于顺序");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("重复"));
        }
    }

    @Test
    public void successfulGrantReplayReturnsOriginalBeforeCurrentDefinitionOrLimit() {
        FakeStore store = new FakeStore();
        RecordingCommandStore commands = new RecordingCommandStore();
        UserItemService service = new UserItemService(catalog, store, new FakeAudit(), commands);
        ItemChangeContext first = ItemChangeContext.of(7L, ItemChangeReason.GM_GRANT, "replay-grant",
                List.of(Item.of(ItemType.PROP, 102, 2)));

        assertEquals(ItemResult.SUCCESS, service.grant(first));
        long before = store.amount(7L, ItemType.PROP, 102);
        int writesBefore = store.writes.size();

        // 定义目录整体失效、当前余额也已到上限：重放仍必须先回答“这条命令做过，结果是成功”。
        ItemCatalog unavailable = (type, id) -> {
            throw new AssertionError("历史命令重放不得重新查询定义");
        };
        UserItemService replayService = new UserItemService(unavailable, store, new FakeAudit(), commands);
        ItemChangeContext replay = ItemChangeContext.of(7L, ItemChangeReason.GM_GRANT, "replay-grant",
                List.of(Item.of(ItemType.PROP, 102, 2)));
        assertEquals(ItemResult.SUCCESS, replayService.grant(replay));
        assertEquals(before, store.amount(7L, ItemType.PROP, 102));
        assertEquals(writesBefore, store.writes.size());
        assertEquals(1, commands.records.size());
    }

    @Test
    public void successfulReduceReplayDoesNotRecheckInsufficientBalance() {
        FakeStore store = new FakeStore();
        RecordingCommandStore commands = new RecordingCommandStore();
        UserItemService service = new UserItemService(catalog, store, new FakeAudit(), commands);
        store.add(7L, ItemType.PROP, 101, 10L);

        assertEquals(ItemResult.SUCCESS, service.reduce(ItemChangeContext.of(7L,
                ItemChangeReason.CONSUME, "replay-reduce",
                List.of(Item.of(ItemType.PROP, 101, 8)))));
        assertEquals(2L, store.amount(7L, ItemType.PROP, 101));

        // 余额已不足再次扣 8；若先 plan 就会得到 NOT_ENOUGH，而不是原 SUCCESS。
        ItemResult replayed = service.reduce(ItemChangeContext.of(7L, ItemChangeReason.CONSUME,
                "replay-reduce", List.of(Item.of(ItemType.PROP, 101, 8))));
        assertEquals(ItemResult.SUCCESS, replayed);
        assertEquals(2L, store.amount(7L, ItemType.PROP, 101));
        assertEquals(1, commands.records.size());
    }

    @Test
    public void changedPayloadForExistingCommandConflictsBeforeDefinitionLookup() {
        RecordingCommandStore commands = new RecordingCommandStore();
        ItemCommand original = new ItemCommand("replay-conflict", 7L, ItemChangeReason.GM_GRANT,
                List.of(new ItemCommand.Delta(ItemType.PROP, 102, 2L)));
        commands.save(new ItemCommandRecordStore.Record("replay-conflict", 7L,
                ItemCommandDigests.digestOf(original), ItemResult.SUCCESS.name(), 1L, "", ""));
        ItemCatalog unavailable = (type, id) -> {
            throw new AssertionError("载荷冲突应在定义查询之前拒绝");
        };
        UserItemService service = new UserItemService(unavailable, new FakeStore(),
                new FakeAudit(), commands);

        try {
            service.grant(ItemChangeContext.of(7L, ItemChangeReason.GM_GRANT, "replay-conflict",
                    List.of(Item.of(ItemType.PROP, 102, 3))));
            fail("同 commandId 换数量必须冲突");
        } catch (ItemCommandConflictException expected) {
            assertTrue(expected.getMessage().contains("不能被复用"));
        }
    }

    @Test
    public void reclaimOverdraftRequiresOperatorAndRecordsOperatorAndReason() {
        ItemStore store = new ItemStore() {
            private final Map<Integer, Long> balances = new LinkedHashMap<>();

            @Override
            public Map<Integer, Long> read(long userId, ItemType type) {
                return new LinkedHashMap<>(balances);
            }

            @Override
            public void add(long userId, ItemType type, int defineId, long amount) {
                balances.merge(defineId, amount, Long::sum);
            }

            @Override
            public boolean subtract(long userId, ItemType type, int defineId, long amount) {
                long current = balances.getOrDefault(defineId, 0L);
                if (current < amount) {
                    return false;
                }
                balances.put(defineId, current - amount);
                return true;
            }

            @Override
            public boolean applyDeltas(long userId, Map<ItemType, Map<Integer, Long>> deltas,
                                       boolean allowOverdraft) {
                for (Map.Entry<ItemType, Map<Integer, Long>> byType : deltas.entrySet()) {
                    for (Map.Entry<Integer, Long> entry : byType.getValue().entrySet()) {
                        long next = balances.getOrDefault(entry.getKey(), 0L) + entry.getValue();
                        if (!allowOverdraft && next < 0L) {
                            return false;
                        }
                        balances.put(entry.getKey(), next);
                    }
                }
                return true;
            }
        };
        RecordingCommandStore commands = new RecordingCommandStore();
        UserItemService service = new UserItemService(catalog, store, new FakeAudit(), commands);

        ItemResult denied = service.reduce(ItemChangeContext.of(7L, ItemChangeReason.RECLAIM,
                "reclaim-1", List.of(Item.of(ItemType.PROP, 102, 1))));
        assertEquals("RECLAIM 没有操作员必须拒绝", ItemResult.PARAM_ERROR, denied);
        assertTrue("拒绝时不能写命令记录", commands.records.isEmpty());
        assertEquals(0L, store.read(7L, ItemType.PROP).getOrDefault(102, 0L).longValue());

        ItemResult ok = service.reduce(ItemChangeContext.of(7L, ItemChangeReason.RECLAIM,
                "reclaim-2", List.of(Item.of(ItemType.PROP, 102, 3)), "gm-alice"));
        assertEquals(ItemResult.SUCCESS, ok);
        assertEquals(-3L, store.read(7L, ItemType.PROP).getOrDefault(102, 0L).longValue());
        ItemCommandRecordStore.Record rec = commands.records.get("reclaim-2");
        assertEquals("gm-alice", rec.operator());
        assertEquals(ItemChangeReason.RECLAIM, rec.reason());
    }

    /** 只保存成功记录的测试判重口。 */
    private static final class RecordingCommandStore implements ItemCommandRecordStore {

        private final Map<String, Record> records = new LinkedHashMap<>();

        @Override
        public Optional<Record> find(long userId, String commandId) {
            Record record = records.get(commandId);
            return record != null && record.userId() == userId ? Optional.of(record) : Optional.empty();
        }

        @Override
        public void save(Record record) {
            records.put(record.commandId(), record);
        }

        @Override
        public void saveAll(List<Record> records) {
            records.forEach(this::save);
        }
    }

    @Test
    public void unlimitedDefineDoesNotReadStore() {
        // 无上限的物品不该读库：这里用一个「一读就抛」的存储来钉住。
        ItemStore noReads = new ItemStore() {
            @Override
            public Map<Integer, Long> read(long userId, ItemType type) {
                throw new AssertionError("无上限的物品不应该读持有表");
            }

            @Override
            public void add(long userId, ItemType type, int defineId, long amount) {
            }

            @Override
            public boolean subtract(long userId, ItemType type, int defineId, long amount) {
                return true;
            }
        };

        ItemResult result = new UserItemService(catalog, noReads).grant(ItemChangeContext.ofGenerated(7L,
                ItemChangeReason.GM_GRANT, List.of(Item.of(ItemType.CURRENCY, 1, 1))));

        assertEquals(ItemResult.SUCCESS, result);
    }
}
