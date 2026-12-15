package com.zyd.game.gameserver.user.pay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.Test;

import com.zyd.game.gameserver.constant.ResultConst;
import com.zyd.game.gameserver.peer.PeerMailDeliverOperation;
import com.zyd.game.gameserver.peer.TokenGuard;
import com.zyd.game.gameserver.user.item.ItemAuditStore;
import com.zyd.game.gameserver.user.item.ItemCommand;
import com.zyd.game.gameserver.user.item.ItemCommandRecordStore;
import com.zyd.game.gameserver.user.item.ItemStore;
import com.zyd.game.gameserver.user.item.ItemWriteUnknownException;
import com.zyd.game.gameserver.user.item.UserItemService;
import com.zyd.game.gameserver.user.item.UserItemWriteGate;
import com.zyd.game.misc.item.ItemChangeReason;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemResult;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.item.SimpleItemCatalog;
import com.zyd.game.misc.mail.MailDraft;
import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.userpay.PayDeliverCodec;
import com.zyd.game.rpc.userpay.PayDeliverReply;
import com.zyd.game.rpc.userpay.PayDeliverRequest;
import com.zyd.game.rpc.userpay.PayPayloads;
import com.zyd.game.rpc.userpay.UserPayCalls;

/**
 * 入站操作 {@code user.pay.deliver} 的行为：三态映射、通道冻结、摘要自洽、重试只发一次。
 *
 * <p>用 {@code PeerBindings} 绑出来的处理器直接调用（{@link PeerCall}），不起 gRPC ——
 * 要验的是「编解码 + 业务判断」，网络层已有它自己的用例。
 *
 * <p>几条最容易被改错的边界，各有用例钉住：
 * <ul>
 *   <li><b>业务拒绝不抛异常</b>（{@code REJECTED}）：抛出去会被框架折成 {@code FAILED}，
 *       而调用方对 {@code FAILED} 的动作是「按原 id 重查」、对 {@code REJECTED} 是「归档」；</li>
 *   <li><b>写闸门超时必须抛</b>：折成 {@code REJECTED} 会让支付入口换 id 重发 = 重复发货；</li>
 *   <li><b>通道按请求执行</b>：邮件通道不碰库存，库存通道不发邮件。</li>
 * </ul>
 *
 * <p><b>JUnit 4.12</b>：没有 {@code assertThrows}，期望异常用「try + fail」写法。
 */
public class PeerPayDeliverOperationTest {

    /** 余额表（权威）。 */
    private static final class FakeStore implements ItemStore {

        private final Map<String, Long> amounts = new LinkedHashMap<>();

        private final List<String> writes = new ArrayList<>();

        /** 非空时：{@code add} 抛它（模拟「写了一半、结果未知」）。 */
        private ItemWriteUnknownException unknownOnAdd;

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
            if (unknownOnAdd != null) {
                throw unknownOnAdd;
            }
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

    /** 邮箱投递的假实现：记下投递过的命令身份与草稿，按 sourceCommandId 判重。 */
    private static final class FakeMailDelivery implements PeerMailDeliverOperation.Delivery {

        private final Map<String, Long> delivered = new LinkedHashMap<>();

        private final List<MailDraft> drafts = new ArrayList<>();

        private long nextId = 100;

        @Override
        public Optional<Long> deliver(String sourceCommandId, MailDraft draft) {
            Long existing = delivered.get(sourceCommandId);
            if (existing != null) {
                return Optional.empty();
            }
            long id = nextId++;
            delivered.put(sourceCommandId, id);
            drafts.add(draft);
            return Optional.of(id);
        }
    }

    /** currency 1：不限；currency 5：上限 30；prop 42：不限。 */
    private static final SimpleItemCatalog CATALOG = SimpleItemCatalog.of(
            ItemDefine.unlimited(ItemType.CURRENCY, 1),
            new ItemDefine(ItemType.CURRENCY, 5, 30L, true),
            ItemDefine.unlimited(ItemType.PROP, 42));

    private final FakeStore balance = new FakeStore();

    private final FakeAuditStore audit = new FakeAuditStore();

    private final FakeRecordStore records = new FakeRecordStore();

    private final UserItemService service = new UserItemService(CATALOG, balance, audit, records);

    private final FakeMailDelivery mail = new FakeMailDelivery();

    @Test
    public void inventoryGrantCommitsOk() {
        PayDeliverReply reply = call(handlers(service, ""),
                request("pay:ORD-1", "ORD-1", PayDeliverRequest.VIA_INVENTORY, "currency:1:500"));

        assertEquals("pay:ORD-1", reply.commandId());
        assertEquals(PayDeliverReply.OUTCOME_COMMITTED, reply.outcome());
        assertEquals(PeerPayDeliverOperation.RESULT_OK, reply.resultCode());
        assertEquals(500L, balance.amount(ItemType.CURRENCY, 1));
    }

    @Test
    public void retryOfSameCommandCommitsOnceAndReportsDuplicate() {
        assertEquals(PayDeliverReply.OUTCOME_COMMITTED,
                call(handlers(service, ""), request("pay:ORD-1", "ORD-1", PayDeliverRequest.VIA_INVENTORY,
                        "currency:1:5")).outcome());
        PayDeliverReply second = call(handlers(service, ""), request("pay:ORD-1", "ORD-1",
                PayDeliverRequest.VIA_INVENTORY, "currency:1:5"));

        assertEquals(PayDeliverReply.OUTCOME_COMMITTED, second.outcome());
        assertEquals(PeerPayDeliverOperation.RESULT_DUPLICATE, second.resultCode());
        assertEquals("同一条命令重试不能重复加钱", 5L, balance.amount(ItemType.CURRENCY, 1));
        assertEquals(1, records.records.size());
    }

    @Test
    public void payloadDigestMustMatchContent() {
        PayDeliverRequest request = request("pay:ORD-1", "ORD-1", PayDeliverRequest.VIA_INVENTORY,
                "currency:1:5");
        // 改内容、不重算摘要：这是「调用方（或攻击者）想发别的东西」的形态。
        PayDeliverRequest tampered = new PayDeliverRequest(request.commandId(), request.orderId(),
                request.userId(), request.zoneId(), request.productId(), request.amountCent(),
                request.channel(), request.paidTimeMs(), request.deliverVia(), "currency:1:999",
                request.payloadDigest());

        PayDeliverReply reply = call(handlers(service, ""), tampered);

        assertEquals(PayDeliverReply.OUTCOME_REJECTED, reply.outcome());
        assertEquals(PeerPayDeliverOperation.RESULT_PAYLOAD_MISMATCH, reply.resultCode());
        assertTrue("一个字节都不该写", balance.writes.isEmpty());
    }

    @Test
    public void sameCommandIdWithDifferentContentIsRejectedAsConflict() {
        call(handlers(service, ""), request("pay:ORD-1", "ORD-1", PayDeliverRequest.VIA_INVENTORY,
                "currency:1:5"));

        PayDeliverReply reply = call(handlers(service, ""), request("pay:ORD-1", "ORD-1",
                PayDeliverRequest.VIA_INVENTORY, "currency:1:6"));

        assertEquals("换内容复用身份必须定案为拒绝，而不是 FAILED（后者会让调用方重试）",
                PayDeliverReply.OUTCOME_REJECTED, reply.outcome());
        assertEquals(PeerPayDeliverOperation.RESULT_COMMAND_CONFLICT, reply.resultCode());
        assertEquals("冲突时不能再加一次", 5L, balance.amount(ItemType.CURRENCY, 1));
    }

    @Test
    public void exceedLimitIsRejectedNotThrown() {
        balance.put(ItemType.CURRENCY, 5, 30L);

        PayDeliverReply reply = call(handlers(service, ""), request("pay:ORD-1", "ORD-1",
                PayDeliverRequest.VIA_INVENTORY, "currency:5:20"));

        assertEquals(PayDeliverReply.OUTCOME_REJECTED, reply.outcome());
        assertEquals(ItemResult.EXCEED_LIMIT.name(), reply.resultCode());
        assertEquals("被拒绝的命令一项都不该写", 30L, balance.amount(ItemType.CURRENCY, 5));
    }

    @Test
    public void mailChannelDeliversMailAndRetryIsDuplicate() {
        PayDeliverReply first = call(handlers(service, ""), request("pay:ORD-2", "ORD-2",
                PayDeliverRequest.VIA_MAIL, "currency:1:60"));
        PayDeliverReply second = call(handlers(service, ""), request("pay:ORD-2", "ORD-2",
                PayDeliverRequest.VIA_MAIL, "currency:1:60"));

        assertEquals(PayDeliverReply.OUTCOME_COMMITTED, first.outcome());
        assertEquals(PeerPayDeliverOperation.RESULT_OK, first.resultCode());
        assertEquals(PeerPayDeliverOperation.RESULT_DUPLICATE, second.resultCode());
        assertEquals("邮件通道不碰库存", 0L, balance.amount(ItemType.CURRENCY, 1));
        assertEquals("同一命令只入箱一次", 1, mail.drafts.size());
        assertEquals("附件就是发货内容", "currency", mail.drafts.get(0).attachments().get(0).type());
        assertEquals(ItemChangeReason.PAYMENT, mail.drafts.get(0).reason());
    }

    @Test
    public void mailChannelWithoutMailboxIsRejected() {
        PayDeliverReply reply = call(handlers(service, "", Optional.empty()), request("pay:ORD-2", "ORD-2",
                PayDeliverRequest.VIA_MAIL, "currency:1:60"));

        assertEquals(PayDeliverReply.OUTCOME_REJECTED, reply.outcome());
        assertEquals(PeerPayDeliverOperation.RESULT_MAIL_NOT_AVAILABLE, reply.resultCode());
        assertTrue("邮箱没写、库存也不该写", balance.writes.isEmpty());
    }

    @Test
    public void serviceNotAssembledThrowsInsteadOfRejecting() {
        try {
            call(handlers(null, ""), request("pay:ORD-1", "ORD-1", PayDeliverRequest.VIA_INVENTORY,
                    "currency:1:1"));
            fail("未装配写服务必须抛，而不是回 REJECTED");
        } catch (PeerCallRejectedException e) {
            assertEquals("ITEM_SERVICE_NOT_AVAILABLE", e.reason());
            assertTrue(e.getMessage(), e.getMessage().contains("未装配"));
        }
    }

    @Test
    public void unknownItemTypeIsRejected() {
        PayDeliverReply reply = call(handlers(service, ""), request("pay:ORD-1", "ORD-1",
                PayDeliverRequest.VIA_INVENTORY, "gold:1:1"));

        assertEquals(PayDeliverReply.OUTCOME_REJECTED, reply.outcome());
        assertEquals(ItemResult.PARAM_ERROR.name(), reply.resultCode());
    }

    @Test
    public void unknownWriteOutcomePropagatesInsteadOfBeingRejected() {
        balance.unknownOnAdd = new ItemWriteUnknownException("写了一半：结果未知");

        try {
            call(handlers(service, ""),
                    request("pay:ORD-1", "ORD-1", PayDeliverRequest.VIA_INVENTORY, "currency:1:1"));
            fail("结果未知必须原样抛：折成 REJECTED 会让支付入口换 id 重发 = 重复发货");
        } catch (ItemWriteUnknownException expected) {
            assertTrue(expected.getMessage().contains("未知"));
        }
    }

    @Test
    public void wrongTokenIsRejectedBeforeAnyWrite() {
        Map<String, PeerCallHandler> handlers = handlers(service, "secret");

        try {
            invoke(handlers, request("pay:ORD-1", "ORD-1", PayDeliverRequest.VIA_INVENTORY,
                    "currency:1:1"), "wrong");
            fail("口令不匹配必须拒绝");
        } catch (PeerCallRejectedException e) {
            assertEquals(TokenGuard.REASON_BAD_TOKEN, e.reason());
        }
        assertTrue("口令不对时一个字节都不该写", balance.writes.isEmpty());
    }

    private Map<String, PeerCallHandler> handlers(UserItemService service, String token) {
        return handlers(service, token, Optional.of(mail), inlineGate());
    }

    private Map<String, PeerCallHandler> handlers(UserItemService service, String token,
                                                  Optional<PeerMailDeliverOperation.Delivery> mailDelivery) {
        return handlers(service, token, mailDelivery, inlineGate());
    }

    private static Map<String, PeerCallHandler> handlers(UserItemService service, String token,
                                                         Optional<PeerMailDeliverOperation.Delivery> mailDelivery,
                                                         UserItemWriteGate gate) {
        return PeerPayDeliverOperation.bind(() -> service, token, gate, () -> mailDelivery);
    }

    private static UserItemWriteGate inlineGate() {
        // 构造器是包内可见的（不跨包暴露「换个执行器」的口子）；用例在 item 包外用反射拿到它。
        try {
            java.lang.reflect.Constructor<UserItemWriteGate> ctor = UserItemWriteGate.class.getDeclaredConstructor(
                    UserItemWriteGate.OnlineCheck.class, UserItemWriteGate.SerialDispatcher.class, long.class);
            ctor.setAccessible(true);
            return ctor.newInstance((UserItemWriteGate.OnlineCheck) userId -> false,
                    (UserItemWriteGate.SerialDispatcher) (userId, work) -> {
                        work.run();
                        return ResultConst.SUCCESS;
                    }, 1_000L);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("无法构造内联写闸门", e);
        }
    }

    private static PayDeliverRequest request(String commandId, String orderId, String deliverVia,
                                             String itemsText) {
        String digest = PayPayloads.canonical(orderId, 1001L, 18, "gem_pack_1", 600L, "alipay",
                deliverVia, itemsText);
        return new PayDeliverRequest(commandId, orderId, 1001L, 18, "gem_pack_1", 600L, "alipay",
                1_766_000_000_000L, deliverVia, itemsText, PayPayloads.sha256Hex(digest));
    }

    private static PayDeliverReply call(Map<String, PeerCallHandler> handlers, PayDeliverRequest request) {
        return invoke(handlers, request, "");
    }

    private static PayDeliverReply invoke(Map<String, PeerCallHandler> handlers, PayDeliverRequest request,
                                          String token) {
        PeerCallHandler handler = handlers.get(UserPayCalls.OPERATION);
        Map<String, String> context = (token == null || token.isEmpty()) ? Map.of() : Map.of("token", token);
        PayDeliverCodec codec = new PayDeliverCodec();
        try {
            byte[] replyPayload = handler.handle(new PeerCall(UserPayCalls.OPERATION, context,
                    codec.encodeRequest(new Object[] {request}))).payload();
            return (PayDeliverReply) codec.decodeReply(replyPayload);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("处理器抛了受检异常（契约不应声明 checked）", e);
        }
    }
}
