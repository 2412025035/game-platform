package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.Test;

import com.zyd.game.misc.item.ItemChangeReason;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemOverflowRule;
import com.zyd.game.misc.item.ItemResult;
import com.zyd.game.misc.item.ItemStorageMode;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.item.SimpleItemCatalog;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailDraft;
import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.useritem.ItemGrantCodec;
import com.zyd.game.rpc.useritem.ItemGrantConfirmation;
import com.zyd.game.rpc.useritem.ItemGrantReply;
import com.zyd.game.rpc.useritem.ItemGrantRequest;
import com.zyd.game.rpc.useritem.UserItemCalls;
import com.zyd.game.gameserver.peer.PeerMailDeliverOperation;
import com.zyd.game.gameserver.zone.placement.PlacementDecision;

/**
 * 入站操作 {@code user.item.grant} 的行为：业务结论走应答、部署故障才抛、重试只写一次。
 *
 * <p>用 {@code PeerBindings} 绑出来的处理器直接调用（{@link PeerCall}），不起 gRPC ——
 * 要验的是「编解码 + 业务判断」，网络层已有它自己的用例。
 *
 * <p>三条最容易被改错的边界，各有用例钉住：
 * <ul>
 *   <li><b>业务拒绝不抛异常</b>（{@code REJECTED}）：抛出去会被框架折成 {@code FAILED}，
 *       而调用方对 {@code FAILED} 的动作是「重试」、对 {@code REJECTED} 是「归档」—— 两者相反；</li>
 *   <li><b>装配缺失才抛</b>（{@code ITEM_SERVICE_NOT_AVAILABLE}）：回 {@code REJECTED} 会让 GM
 *       把「部署漏配」归档成「业务拒绝」；</li>
 *   <li><b>缺 {@code commandId} 直接拒</b>：补一个 UUID 就等于服务端自己造命令身份，
 *       重试永远查不到记录。</li>
 * </ul>
 *
 * <p><b>JUnit 4.12</b>：没有 {@code assertThrows}，期望异常用「try + fail」写法。
 */
public class PeerItemGrantOperationTest {

    /** 余额表（权威）。 */
    private static final class FakeStore implements ItemStore {

        private final Map<String, Long> amounts = new LinkedHashMap<>();

        private final List<String> writes = new ArrayList<>();

        @Override
        public Map<Integer, Long> read(long userId, ItemType type) {
            Map<Integer, Long> result = new LinkedHashMap<>();
            String prefix = type.storageName() + "|";
            amounts.forEach((key, amount) -> {
                if (key.startsWith(prefix)) {
                    result.put(Integer.parseInt(key.substring(prefix.length())), amount);
                }
            });
            return result;
        }

        @Override
        public void add(long userId, ItemType type, int defineId, long amount) {
            writes.add("add " + key(type, defineId) + "x" + amount);
            amounts.merge(key(type, defineId), amount, Long::sum);
        }

        @Override
        public boolean subtract(long userId, ItemType type, int defineId, long amount) {
            throw new UnsupportedOperationException("发放不该扣减");
        }

        void put(ItemType type, int defineId, long amount) {
            amounts.put(key(type, defineId), amount);
        }

        long amount(ItemType type, int defineId) {
            return amounts.getOrDefault(key(type, defineId), 0L);
        }

        static String key(ItemType type, int defineId) {
            return type.storageName() + "|" + defineId;
        }
    }

    private static final class FakeAuditStore implements ItemAuditStore {

        private final Map<String, ItemCommand> recorded = new LinkedHashMap<>();

        @Override
        public void record(ItemCommand command) {
            recorded.put(command.commandId(), command);
        }

        @Override
        public void recordAll(List<ItemCommand> commands) {
            commands.forEach(this::record);
        }
    }

    private static final class FakeRecordStore implements ItemCommandRecordStore {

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

    /** currency 1：不限；currency 5：上限 30；prop 42：不限。全部形态 ROW（不牵扯审计）。 */
    private static final SimpleItemCatalog CATALOG = SimpleItemCatalog.of(
            ItemDefine.unlimited(ItemType.CURRENCY, 1),
            new ItemDefine(ItemType.CURRENCY, 5, 30L, true),
            ItemDefine.unlimited(ItemType.PROP, 42));

    private final FakeStore balance = new FakeStore();

    private final FakeAuditStore audit = new FakeAuditStore();

    private final FakeRecordStore records = new FakeRecordStore();

    private final UserItemService service = new UserItemService(CATALOG, balance, audit, records);

    @Test
    public void grantsAndRepliesCommitted() {
        ItemGrantReply reply = call(handlers(service, ""),
                request("GM20261126001", 7L, row("currency", 1, 500)));

        assertEquals("GM20261126001", reply.commandId());
        assertEquals(ItemGrantReply.OUTCOME_COMMITTED, reply.outcome());
        assertEquals(ItemResult.SUCCESS.name(), reply.resultCode());
        assertEquals("成功时不该有给人看的错误说明", "", reply.message());
        assertEquals(500L, balance.amount(ItemType.CURRENCY, 1));
        assertEquals("发放命令记录必须保存操作员，负余额/追缴才有可解释证据",
                "alice", records.records.get("GM20261126001").operator());
        assertEquals(ItemChangeReason.GM_GRANT, records.records.get("GM20261126001").reason());
    }

    @Test
    public void reclaimWithoutOperatorIsRejectedBeforeAnyWrite() {
        ItemGrantRequest request = new ItemGrantRequest("reclaim-1", 7L, ItemChangeReason.RECLAIM, "",
                List.of(row("currency", 1, 5)), null);

        ItemGrantReply reply = call(handlers(service, ""), request);

        assertEquals(ItemGrantReply.OUTCOME_REJECTED, reply.outcome());
        assertEquals(ItemResult.PARAM_ERROR.name(), reply.resultCode());
        assertEquals("被拒绝的 RECLAIM 一个字节都不该写", 0L, balance.amount(ItemType.CURRENCY, 1));
        assertTrue(records.records.isEmpty());
    }

    @Test
    public void retryOfSameCommandCommitsOnce() {
        // 上游重试（同 commandId、同载荷）：应答仍是 COMMITTED（对调用方结论相同：资产只有一份），
        // 但余额只能加一次。
        assertEquals(ItemGrantReply.OUTCOME_COMMITTED,
                call(handlers(service, ""), request("cmd-1", 7L, row("currency", 1, 5))).outcome());
        assertEquals(ItemGrantReply.OUTCOME_COMMITTED,
                call(handlers(service, ""), request("cmd-1", 7L, row("currency", 1, 5))).outcome());

        assertEquals("同一条命令重试不能重复加钱", 5L, balance.amount(ItemType.CURRENCY, 1));
        assertEquals(1, records.records.size());
    }

    @Test
    public void sameCommandIdWithDifferentPayloadIsRejectedAsConflict() {
        call(handlers(service, ""), request("cmd-1", 7L, row("currency", 1, 5)));

        ItemGrantReply reply = call(handlers(service, ""),
                request("cmd-1", 7L, row("currency", 1, 6)));

        assertEquals("换内容复用身份必须定案为拒绝，而不是 FAILED（后者会让调用方重试）",
                ItemGrantReply.OUTCOME_REJECTED, reply.outcome());
        assertEquals("COMMAND_CONFLICT", reply.resultCode());
        assertTrue("冲突说明要指出命令 id，实际：" + reply.message(), reply.message().contains("cmd-1"));
        assertEquals("冲突时不能再加一次", 5L, balance.amount(ItemType.CURRENCY, 1));
    }

    @Test
    public void exceedLimitIsRejectedNotThrown() {
        // 已经顶到上限 30：截断之后一个都进不去，所以整笔拒收（还能进去一部分的情况算成功）。
        balance.put(ItemType.CURRENCY, 5, 30L);

        ItemGrantReply reply = call(handlers(service, ""),
                request("cmd-1", 7L, row("currency", 5, 20)));

        assertEquals(ItemGrantReply.OUTCOME_REJECTED, reply.outcome());
        assertEquals(ItemResult.EXCEED_LIMIT.name(), reply.resultCode());
        assertTrue("拒绝原因要给人看，实际：" + reply.message(),
                reply.message().contains("上限") && reply.message().contains("5"));
        assertEquals("被拒绝的命令一项都不该写", 30L, balance.amount(ItemType.CURRENCY, 5));
        assertTrue("被拒绝的命令不记（重试可重新求值）", records.records.isEmpty());
    }

    @Test
    public void defineNotExistIsRejected() {
        ItemGrantReply reply = call(handlers(service, ""),
                request("cmd-1", 7L, row("currency", 999, 1)));

        assertEquals(ItemGrantReply.OUTCOME_REJECTED, reply.outcome());
        assertEquals(ItemResult.DEFINE_NOT_EXIST.name(), reply.resultCode());
        assertTrue(reply.message(), reply.message().contains("不存在"));
    }

    @Test
    public void missingCommandIdIsRejected() {
        for (String commandId : new String[] {null, "", "   "}) {
            try {
                call(handlers(service, ""), request(commandId, 7L, row("currency", 1, 1)));
                fail("缺 commandId 必须拒绝：服务端补一个会让重试变成新命令，实际收到 " + commandId);
            } catch (PeerCallRejectedException e) {
                assertEquals("BAD_REQUEST", e.reason());
                assertTrue(e.getMessage(), e.getMessage().contains("commandId"));
            }
        }
        assertTrue("一个字节都不该写", balance.writes.isEmpty());
    }

    @Test
    public void serviceNotAssembledThrowsInsteadOfRejecting() {
        // 部署漏配物品库：连业务结论都算不出来。回 REJECTED 会让 GM 把它归档成「业务拒绝」。
        try {
            call(handlers(null, ""), request("cmd-1", 7L, row("currency", 1, 1)));
            fail("未装配写服务必须抛，而不是回 REJECTED");
        } catch (PeerCallRejectedException e) {
            assertEquals("ITEM_SERVICE_NOT_AVAILABLE", e.reason());
            assertTrue(e.getMessage(), e.getMessage().contains("未装配"));
        }
    }

    @Test
    public void nonPositiveAmountIsBadRequestNotRetryableFailure() {
        for (long amount : new long[] {0L, -1L}) {
            try {
                call(handlers(service, ""), request("cmd-1", 7L, row("currency", 1, amount)));
                fail("数量非正必须拒绝（扣减走另一条命令），实际 " + amount);
            } catch (PeerCallRejectedException e) {
                assertEquals("BAD_REQUEST", e.reason());
            }
        }
    }

    @Test
    public void nonPositiveUserIdIsRejected() {
        try {
            call(handlers(service, ""), request("cmd-1", 0L, row("currency", 1, 1)));
            fail("userId<=0 永远查不到行，必须在业务之前拒绝");
        } catch (PeerCallRejectedException e) {
            assertEquals("BAD_REQUEST", e.reason());
        }
    }

    @Test
    public void unknownItemTypeIsRejectedWithHint() {
        try {
            call(handlers(service, ""), request("cmd-1", 7L, row("gold", 1, 1)));
            fail("未知种类必须拒绝");
        } catch (PeerCallRejectedException e) {
            assertEquals("BAD_REQUEST", e.reason());
            assertTrue("错误消息要回显收到的种类名，实际：" + e.getMessage(),
                    e.getMessage().contains("gold"));
        }
    }

    @Test
    public void emptyItemListCannotEvenBeEncoded() {
        // 空命令在编码端就被拒（{@code ItemGrantCodec.encodeRequest}），所以操作层那条
        // 「至少一项」的校验是第二道防线，正常路径到不了 —— 用例守的是「线格式不接受空命令」。
        try {
            new ItemGrantCodec().encodeRequest(new Object[] {
                    new ItemGrantRequest("cmd-1", 7L, "GM_GRANT", "", List.of(), null)});
            fail("空命令不该能编码：它只会在服务端白走一趟校验");
        } catch (IllegalArgumentException expected) {
            assertTrue(true);
        }
        assertTrue("一个字节都不该写", balance.writes.isEmpty());
    }

    @Test
    public void previewGuardContextIsPassedToServiceOnFirstDispatch() {
        // 审批冻结的上下文（C4）：首次派发要复核新鲜度；摘要不一致时游戏服拒绝执行。
        ItemGrantConfirmation confirmation = new ItemGrantConfirmation(
                ItemGrantRequest.PATH_INVENTORY, "inst-1", 42L, "def-digest", true);

        ItemGrantReply reply = call(handlers(service, ""),
                requestWithConfirmation("cmd-c4", 7L, confirmation, row("currency", 1, 5)));

        assertEquals(ItemGrantReply.OUTCOME_REJECTED, reply.outcome());
        assertEquals(ItemPreviewStaleException.REASON, reply.resultCode());
        assertTrue("要说明是预览过期：" + reply.message(), reply.message().contains("重新预览"));
        assertTrue("过期时一项都不该写", balance.writes.isEmpty());
    }

    @Test
    public void retryWithConfirmationSkipsFreshnessButKeepsPath() {
        // checkFreshness=false 的重试：不因修订号复核而误判过期（对端可能已执行过）。
        ItemGrantConfirmation confirmation = new ItemGrantConfirmation(
                ItemGrantRequest.PATH_INVENTORY, "stale-instance", 1L, "stale-digest", false);

        ItemGrantReply reply = call(handlers(service, ""),
                requestWithConfirmation("cmd-c4-retry", 7L, confirmation, row("currency", 1, 5)));

        assertEquals(ItemGrantReply.OUTCOME_COMMITTED, reply.outcome());
        assertEquals(5L, balance.amount(ItemType.CURRENCY, 1));
    }

    @Test
    public void fixedInventoryPathRetryStaysInventoryAfterUserGoesOffline() {
        FakeMailbox mailbox = new FakeMailbox();
        java.util.concurrent.atomic.AtomicBoolean online = new java.util.concurrent.atomic.AtomicBoolean(true);
        Map<String, PeerCallHandler> handlers = PeerItemGrantOperation.bind(() -> service, "",
                inlineGate(), userId -> online.get(), () -> Optional.of(mailbox::deliver));
        ItemGrantConfirmation confirmation = ItemGrantConfirmation.retry(ItemGrantRequest.PATH_INVENTORY);

        assertEquals(ItemGrantReply.OUTCOME_COMMITTED, call(handlers,
                requestWithConfirmation("cmd-path-inv", 7L, confirmation,
                        row("currency", 1, 5))).outcome());
        online.set(false);
        ItemGrantReply retry = call(handlers,
                requestWithConfirmation("cmd-path-inv", 7L, confirmation, row("currency", 1, 5)));

        assertEquals("重试复用原结果，不因当前离线改走邮件",
                ItemGrantReply.OUTCOME_COMMITTED, retry.outcome());
        assertEquals(ItemResult.SUCCESS.name(), retry.resultCode());
        assertEquals("库存只发一次", 5L, balance.amount(ItemType.CURRENCY, 1));
        assertTrue("INVENTORY 路径的重试不得改投邮件", mailbox.drafts.isEmpty());
    }

    @Test
    public void fixedMailPathRetryStaysMailAfterUserComesOnline() {
        FakeMailbox mailbox = new FakeMailbox();
        java.util.concurrent.atomic.AtomicBoolean online = new java.util.concurrent.atomic.AtomicBoolean(false);
        Map<String, PeerCallHandler> handlers = PeerItemGrantOperation.bind(() -> service, "",
                inlineGate(), userId -> online.get(), () -> Optional.of(mailbox::deliver));
        ItemGrantConfirmation confirmation = ItemGrantConfirmation.retry(ItemGrantRequest.PATH_MAIL);

        assertEquals(ItemGrantReply.OUTCOME_COMMITTED, call(handlers,
                requestWithConfirmation("cmd-path-mail", 7L, confirmation,
                        row("currency", 1, 5))).outcome());
        online.set(true);
        ItemGrantReply retry = call(handlers,
                requestWithConfirmation("cmd-path-mail", 7L, confirmation, row("currency", 1, 5)));

        assertEquals(PeerItemGrantOperation.RESULT_MAILED, retry.resultCode());
        assertEquals("MAIL 路径的重试不得写库存", 0L, balance.amount(ItemType.CURRENCY, 1));
        assertTrue(balance.writes.isEmpty());
        assertEquals("同一 commandId 只入箱一封", 1, mailbox.drafts.size());
    }

    @Test
    public void fixedMailPathGoesToMailEvenIfUserIsOnline() {
        // 预览在离线时固定为 MAIL；确认时玩家已经上线，仍按固定路径走邮件。
        FakeMailbox mailbox = new FakeMailbox();
        Map<String, PeerCallHandler> handlers = PeerItemGrantOperation.bind(() -> service, "",
                inlineGate(), userId -> true, () -> Optional.of(mailbox::deliver));
        ItemGrantConfirmation confirmation = ItemGrantConfirmation.retry(ItemGrantRequest.PATH_MAIL);

        ItemGrantReply reply = call(handlers,
                requestWithConfirmation("cmd-path-mail-2", 7L, confirmation, row("currency", 1, 5)));

        assertEquals(ItemGrantReply.OUTCOME_COMMITTED, reply.outcome());
        assertEquals(PeerItemGrantOperation.RESULT_MAILED, reply.resultCode());
        assertTrue("MAIL 路径不该写库存", balance.writes.isEmpty());
        assertEquals(1, mailbox.drafts.size());
    }

    @Test
    public void wrongTokenIsRejected() {
        Map<String, PeerCallHandler> handlers = handlers(service, "secret");

        try {
            invoke(handlers, request("cmd-1", 7L, row("currency", 1, 1)), "wrong");
            fail("口令不匹配必须拒绝");
        } catch (PeerCallRejectedException e) {
            assertEquals("BAD_TOKEN", e.reason());
        }
        assertTrue("口令不对时一个字节都不该写", balance.writes.isEmpty());
        assertEquals(ItemGrantReply.OUTCOME_COMMITTED,
                invoke(handlers, request("cmd-2", 7L, row("currency", 1, 1)), "secret").outcome());
    }

    @Test
    public void successfulGrantDoesNotFlushSynchronously() {
        // 2026-11-30 用户定：GM 发放走游戏服自己的刷库节奏，不在回 COMMITTED 之前同步刷。
        // 判据是「刷库口已经不存在」—— 用反射钉住 bind 的重载与 flushNow 都不该回来，
        // 防止有人顺手把同步刷加回去（那会多一条「什么时候刷、失败怎么算」的语义）。
        for (java.lang.reflect.Method method : PeerItemGrantOperation.class.getDeclaredMethods()) {
            if (method.getName().equals("bind") && method.getParameterCount() == 4) {
                throw new AssertionError("bind 不该再有第 4 个参数（刷库口）："
                        + "GM 发放走游戏服自己的刷库节奏");
            }
        }

        ItemGrantReply reply = call(handlers(service, ""),
                request("cmd-1", 7L, row("currency", 1, 5)));

        assertEquals("发放本身照常成功（落库由周期任务负责）",
                ItemGrantReply.OUTCOME_COMMITTED, reply.outcome());
        assertEquals(5L, balance.amount(ItemType.CURRENCY, 1));
    }

    @Test
    public void rejectedGrantWritesNothing() {
        balance.put(ItemType.CURRENCY, 5, 30L);

        ItemGrantReply reply = call(handlers(service, ""),
                request("cmd-1", 7L, row("currency", 5, 20)));

        assertEquals(ItemGrantReply.OUTCOME_REJECTED, reply.outcome());
        assertEquals(30L, balance.amount(ItemType.CURRENCY, 5));
    }

    @Test
    public void gateTimeoutPropagatesAsUnknownInsteadOfRejected() {
        // 闸门超时 = 结果未知（可能已经执行）。它必须是「抛」而不是「REJECTED 应答」：
        // REJECTED 在调用方看来是「确定没执行」，会让人换 id 重发 → 重复发放。
        UserItemWriteGate neverRuns = new UserItemWriteGate(userId -> true,
                (userId, work) -> com.zyd.game.gameserver.constant.ResultConst.SUCCESS, 30L);
        Map<String, PeerCallHandler> handlers = PeerItemGrantOperation.bind(() -> service, "", neverRuns,
                userId -> true, Optional::empty);

        try {
            invoke(handlers, request("cmd-1", 7L, row("currency", 1, 1)), "");
            fail("闸门等不到结果时必须抛（框架折成 FAILED），不能回 REJECTED");
        } catch (ItemWriteUnknownException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("按原 commandId 重查"));
        }
        assertTrue("超时时不能把余额写进去", balance.writes.isEmpty());
    }

    @Test
    public void ownershipRejectionIsRejectedNotUnknown() {
        // 归属层拒绝 = 确定没执行。它必须是 REJECTED 应答（可归档），不能抛成「未定案」——
        // 后者会让 GM 按原 id 重查，而这次拒绝在切主完成前不会变好。
        UserItemWriteGate migrating = new UserItemWriteGate(userId -> true,
                (userId, work) -> com.zyd.game.gameserver.constant.ResultConst.SUCCESS, 1_000L,
                userId -> PlacementDecision.MIGRATING);
        Map<String, PeerCallHandler> handlers = PeerItemGrantOperation.bind(() -> service, "", migrating,
                userId -> true, Optional::empty);

        ItemGrantReply reply = invoke(handlers, request("cmd-1", 7L, row("currency", 1, 1)), "");

        assertEquals(ItemGrantReply.OUTCOME_REJECTED, reply.outcome());
        assertEquals(ItemWriteRejectedException.REASON_MIGRATING, reply.resultCode());
        assertTrue("消息要说明等切主后重试：" + reply.message(),
                reply.message().contains("等切主完成后"));
        assertTrue("拒绝时一项都不该写", balance.writes.isEmpty());
    }

    @Test
    public void bindsOnlyTheGrantOperation() {
        Map<String, PeerCallHandler> handlers = PeerItemGrantOperation.bind(null, "", inlineGate(),
                userId -> true, Optional::empty);

        assertEquals("发放与快照是两个契约：绑定时不能把对方的操作也挂上", 1, handlers.size());
        assertTrue(handlers.containsKey("user.item.grant"));
        assertFalse("快照操作由 PeerItemSnapshotOperation 单独登记（它总是登记，发放只在装配成功时登记）",
                handlers.containsKey("user.item.snapshot"));
        assertEquals(UserItemCalls.OPERATION_GRANT, PeerItemGrantOperation.OPERATION);
    }

    @Test
    public void offlineGrantBecomesMailAndDoesNotTouchInventory() {
        FakeMailbox mailbox = new FakeMailbox();

        ItemGrantReply reply = call(handlersOffline(service, mailbox),
                request("cmd-offline-1", 7L, row("currency", 1, 500)));

        assertEquals("离线发放已完成：东西在邮箱里，等玩家领取",
                ItemGrantReply.OUTCOME_COMMITTED, reply.outcome());
        assertEquals(PeerItemGrantOperation.RESULT_MAILED, reply.resultCode());
        assertTrue("说明要指出东西在哪，实际：" + reply.message(), reply.message().contains("邮件"));
        assertTrue("离线发放不能写库存", balance.writes.isEmpty());
        assertTrue("离线发放不产生库存命令记录", records.records.isEmpty());

        MailDraft draft = mailbox.drafts.get("cmd-offline-1");
        assertTrue("commandId 就是幂等键，邮件必须按它落库", draft != null);
        assertEquals(7L, draft.userId());
        assertEquals("附件要与请求逐项一致", 1, draft.attachments().size());
        MailAttachment attachment = draft.attachments().get(0);
        assertEquals("currency", attachment.type());
        assertEquals(1, attachment.defineId());
        assertEquals(500L, attachment.amount());
        assertEquals("发送人要能追责", "alice", draft.operator());
    }

    @Test
    public void offlineRetryDeliversOneMailOnly() {
        FakeMailbox mailbox = new FakeMailbox();

        assertEquals(ItemGrantReply.OUTCOME_COMMITTED, call(handlersOffline(service, mailbox),
                request("cmd-offline-1", 7L, row("currency", 1, 5))).outcome());
        ItemGrantReply retry = call(handlersOffline(service, mailbox),
                request("cmd-offline-1", 7L, row("currency", 1, 5)));

        assertEquals("重试对调用方的结论相同：资产只有一份",
                ItemGrantReply.OUTCOME_COMMITTED, retry.outcome());
        assertEquals(PeerItemGrantOperation.RESULT_MAILED, retry.resultCode());
        assertEquals("同一 commandId 只入箱一次", 1, mailbox.drafts.size());
        assertTrue("要说明判重命中，实际：" + retry.message(), retry.message().contains("未重复入箱"));
    }

    @Test
    public void offlineGrantWithoutMailboxIsRejectedAndWritesNothing() {
        ItemGrantReply reply = call(handlersOffline(service, null),
                request("cmd-offline-1", 7L, row("currency", 1, 5)));

        assertEquals("邮箱未启用 = 确定没执行：库存与邮箱都没写，可归档后重新受理",
                ItemGrantReply.OUTCOME_REJECTED, reply.outcome());
        assertEquals(PeerItemGrantOperation.RESULT_MAIL_NOT_AVAILABLE, reply.resultCode());
        assertTrue("要说明邮件这条通道不可用，实际：" + reply.message(), reply.message().contains("邮箱"));
        assertTrue(balance.writes.isEmpty());
        assertTrue(records.records.isEmpty());
    }

    @Test
    public void onlineGrantStillGoesToInventoryAndSkipsMailbox() {
        FakeMailbox mailbox = new FakeMailbox();
        Map<String, PeerCallHandler> handlers = PeerItemGrantOperation.bind(() -> service, "",
                inlineGate(), userId -> true, () -> Optional.of(mailbox::deliver));

        ItemGrantReply reply = call(handlers, request("cmd-1", 7L, row("currency", 1, 5)));

        assertEquals(ItemGrantReply.OUTCOME_COMMITTED, reply.outcome());
        assertEquals(ItemResult.SUCCESS.name(), reply.resultCode());
        assertEquals(5L, balance.amount(ItemType.CURRENCY, 1));
        assertTrue("在线用户不该收到邮件", mailbox.drafts.isEmpty());
    }

    /** 离线路径：在线判定固定为「离线」，邮件投递可注入（{@code null} = 邮箱未启用）。 */
    private static Map<String, PeerCallHandler> handlersOffline(UserItemService service, FakeMailbox mailbox) {
        if (mailbox == null) {
            return PeerItemGrantOperation.bind(() -> service, "", inlineGate(), userId -> false,
                    () -> Optional.empty());
        }
        return PeerItemGrantOperation.bind(() -> service, "", inlineGate(), userId -> false,
                () -> Optional.of(mailbox::deliver));
    }

    /** 邮箱替身：按 {@code sourceCommandId} 判重（模拟 {@code user_mail.Uk_User_SourceCmd}）。 */
    private static final class FakeMailbox {

        private final Map<String, MailDraft> drafts = new LinkedHashMap<>();

        Optional<Long> deliver(String sourceCommandId, MailDraft draft) {
            if (drafts.containsKey(sourceCommandId)) {
                return Optional.empty();
            }
            drafts.put(sourceCommandId, draft);
            return Optional.of((long) drafts.size());
        }
    }

    /**
     * 用例里的闸门：一律按「离线 + 直接执行」走。
     *
     * <p>默认闸门（{@link UserItemWriteGate#DEFAULT}）依赖 {@code UserService}，
     * 而它的类初始化会去读引擎配置 —— 单测里起不来（见交接文件坑 23 的同类问题）。
     */
    private static UserItemWriteGate inlineGate() {
        return new UserItemWriteGate(userId -> false,
                (userId, work) -> {
                    work.run();
                    return com.zyd.game.gameserver.constant.ResultConst.SUCCESS;
                },
                1_000L);
    }

    private static Map<String, PeerCallHandler> handlers(UserItemService service, String token) {
        return PeerItemGrantOperation.bind(() -> service, token, inlineGate(), userId -> true,
                Optional::empty);
    }

    private static ItemGrantRequest request(String commandId, long userId, ItemGrantRequest.Row... rows) {
        return new ItemGrantRequest(commandId, userId, ItemChangeReason.GM_GRANT, "alice", List.of(rows), null);
    }

    private static ItemGrantRequest requestWithConfirmation(String commandId, long userId,
                                                            ItemGrantConfirmation confirmation,
                                                            ItemGrantRequest.Row... rows) {
        return new ItemGrantRequest(commandId, userId, ItemChangeReason.GM_GRANT, "alice", List.of(rows),
                confirmation);
    }

    private static ItemGrantRequest.Row row(String type, int defineId, long amount) {
        return new ItemGrantRequest.Row(type, defineId, amount);
    }

    private static ItemGrantReply call(Map<String, PeerCallHandler> handlers, ItemGrantRequest request) {
        return invoke(handlers, request, "");
    }

    private static ItemGrantReply invoke(Map<String, PeerCallHandler> handlers, ItemGrantRequest request,
                                         String token) {
        PeerCallHandler handler = handlers.get(UserItemCalls.OPERATION_GRANT);
        Map<String, String> context = (token == null || token.isEmpty()) ? Map.of() : Map.of("token", token);
        ItemGrantCodec codec = new ItemGrantCodec();
        byte[] replyPayload;
        try {
            replyPayload = handler.handle(new PeerCall(UserItemCalls.OPERATION_GRANT, context,
                    codec.encodeRequest(new Object[] {request}))).payload();
        } catch (RuntimeException e) {
            // 拒绝（BAD_TOKEN / BAD_REQUEST / ITEM_SERVICE_NOT_AVAILABLE）从这里出去，用例按类型断言。
            throw e;
        } catch (Exception e) {
            // PeerCallHandler 声明了受检 Exception；本用例里出现就说明框架契约被改了。
            throw new IllegalStateException("处理器抛了受检异常（契约不应声明 checked）", e);
        }
        // 处理器返回的是已编码字节；用同一个 codec 解回对象，等价于对端的解码路径。
        return (ItemGrantReply) codec.decodeReply(replyPayload);
    }
}
