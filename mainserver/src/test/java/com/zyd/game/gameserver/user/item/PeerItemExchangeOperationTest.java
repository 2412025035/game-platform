package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.Test;

import com.zyd.game.gameserver.constant.ResultConst;
import com.zyd.game.gameserver.zone.placement.PlacementDecision;
import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemChangeReason;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemOverflowRule;
import com.zyd.game.misc.item.ItemResult;
import com.zyd.game.misc.item.ItemStorageMode;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.item.SimpleItemCatalog;
import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.useritem.ItemExchangeCodec;
import com.zyd.game.rpc.useritem.ItemExchangeReply;
import com.zyd.game.rpc.useritem.ItemExchangeRequest;
import com.zyd.game.rpc.useritem.UserItemCalls;

/** 入站 {@code user.item.exchange}：业务结论不抛、未知不写成未执行、半成品必须可见。 */
public class PeerItemExchangeOperationTest {

    private static final SimpleItemCatalog CATALOG = SimpleItemCatalog.of(
            ItemDefine.unlimited(ItemType.CURRENCY, 1),
            ItemDefine.unlimited(ItemType.CURRENCY, 2),
            new ItemDefine(ItemType.CURRENCY, 3, 5L, true, ItemStorageMode.ROW,
                    ItemOverflowRule.REJECT),
            ItemDefine.unlimited(ItemType.PROP, 10));

    private final FakeStore store = new FakeStore();

    private final FakeRecordStore records = new FakeRecordStore();

    private final UserItemService itemService = new UserItemService(CATALOG, store, null, records);

    private final UserItemExchangeService exchangeService =
            new UserItemExchangeService(CATALOG, itemService, records);

    @Test
    public void successfulExchangeReturnsBothSidesAndLeavesTwoCommandRecords() {
        store.put(ItemType.CURRENCY, 1, 100);

        ItemExchangeReply reply = call(handlers(exchangeService, "", inlineGate()),
                request("ex-1", 7L, row("currency", 1, 100), row("currency", 2, 1)));

        assertEquals(ItemExchangeReply.OUTCOME_COMPLETE, reply.outcome());
        assertEquals(ItemResult.SUCCESS.name(), reply.deductResult());
        assertEquals(ItemResult.SUCCESS.name(), reply.grantResult());
        assertEquals(0L, store.amount(ItemType.CURRENCY, 1));
        assertEquals(1L, store.amount(ItemType.CURRENCY, 2));
        assertTrue(records.contains("ex-1:d"));
        assertTrue(records.contains("ex-1:g"));
    }

    @Test
    public void retryOfCompletedExchangeDoesNotWriteAgain() {
        store.put(ItemType.CURRENCY, 1, 100);
        ItemExchangeRequest request = request("ex-replay", 7L,
                row("currency", 1, 100), row("currency", 2, 1));
        Map<String, PeerCallHandler> handlers = handlers(exchangeService, "", inlineGate());

        assertEquals(ItemExchangeReply.OUTCOME_COMPLETE, call(handlers, request).outcome());
        assertEquals(ItemExchangeReply.OUTCOME_COMPLETE, call(handlers, request).outcome());
        assertEquals(2, store.writeCount());
        assertEquals(2, records.size());
    }

    @Test
    public void notEnoughReturnsDeterminateNothingWritten() {
        store.put(ItemType.CURRENCY, 1, 50);

        ItemExchangeReply reply = call(handlers(exchangeService, "", inlineGate()),
                request("ex-poor", 7L, row("currency", 1, 100), row("currency", 2, 1)));

        assertEquals(ItemExchangeReply.OUTCOME_NOT_ENOUGH, reply.outcome());
        assertEquals(ItemResult.NOT_ENOUGH.name(), reply.deductResult());
        assertNull(reply.grantResult());
        assertTrue(reply.message().contains("没有扣减或发放"));
        assertEquals(50L, store.amount(ItemType.CURRENCY, 1));
        assertEquals(0, store.writeCount());
        assertEquals(0, records.size());
    }

    @Test
    public void deductedOnlyIsVisibleAndRetryDoesNotDeductAgain() {
        store.put(ItemType.CURRENCY, 1, 100);
        store.put(ItemType.CURRENCY, 3, 5);
        ItemExchangeRequest request = request("ex-half", 7L,
                row("currency", 1, 100), row("currency", 3, 1));
        Map<String, PeerCallHandler> handlers = handlers(exchangeService, "", inlineGate());

        ItemExchangeReply first = call(handlers, request);
        assertEquals(ItemExchangeReply.OUTCOME_DEDUCTED_ONLY, first.outcome());
        assertEquals(ItemResult.SUCCESS.name(), first.deductResult());
        assertEquals(ItemResult.EXCEED_LIMIT.name(), first.grantResult());
        assertTrue("必须明确已扣未发，实际：" + first.message(), first.message().contains("扣减已生效"));
        assertTrue("必须要求按原单号重试，实际：" + first.message(),
                first.message().contains("同一 exchangeId"));

        ItemExchangeReply retry = call(handlers, request);
        assertEquals(ItemExchangeReply.OUTCOME_DEDUCTED_ONLY, retry.outcome());
        assertEquals(0L, store.amount(ItemType.CURRENCY, 1));
        assertEquals(1, store.writeCount());
        assertFalse(records.contains("ex-half:g"));
    }

    @Test
    public void changingGrantAfterDeductionIsConflictAndWritesNothingNew() {
        store.put(ItemType.CURRENCY, 1, 100);
        store.put(ItemType.CURRENCY, 3, 5);
        Map<String, PeerCallHandler> handlers = handlers(exchangeService, "", inlineGate());
        call(handlers, request("ex-swap", 7L, row("currency", 1, 100), row("currency", 3, 1)));

        ItemExchangeReply conflict = call(handlers,
                request("ex-swap", 7L, row("currency", 1, 100), row("currency", 2, 99)));

        assertEquals(ItemExchangeReply.OUTCOME_CONFLICT, conflict.outcome());
        assertEquals("整单意图绑定在 :d 上，换发放清单也会在恢复 :d 时被发现",
                ItemExchangeReply.RESULT_COMMAND_CONFLICT, conflict.deductResult());
        assertNull(conflict.grantResult());
        assertEquals(0L, store.amount(ItemType.CURRENCY, 2));
        assertEquals(1, store.writeCount());
    }

    @Test
    public void legacyDeductOnlyRecordNeedsReconcileInsteadOfArbitraryGrant() {
        store.put(ItemType.CURRENCY, 1, 100);
        itemService.reduce(ItemChangeContext.of(7L, ItemChangeReason.EXCHANGE, "ex-old:d",
                List.of(Item.of(ItemType.CURRENCY, 1, 100))));

        ItemExchangeReply reply = call(handlers(exchangeService, "", inlineGate()),
                request("ex-old", 7L, row("currency", 1, 100), row("currency", 2, 1)));

        assertEquals(ItemExchangeReply.OUTCOME_NEEDS_RECONCILE, reply.outcome());
        assertTrue(reply.message().contains("人工核对"));
        assertEquals(0L, store.amount(ItemType.CURRENCY, 2));
        assertFalse(records.contains("ex-old:g"));
    }

    @Test
    public void ownershipRejectionIsDeterminateRejected() {
        UserItemWriteGate migrating = new UserItemWriteGate(userId -> false,
                (userId, work) -> ResultConst.SUCCESS, 1_000L,
                userId -> PlacementDecision.MIGRATING);

        ItemExchangeReply reply = call(handlers(exchangeService, "", migrating),
                request("ex-move", 7L, row("currency", 1, 1), row("currency", 2, 1)));

        assertEquals(ItemExchangeReply.OUTCOME_REJECTED, reply.outcome());
        assertEquals(ItemWriteRejectedException.REASON_MIGRATING, reply.deductResult());
        assertEquals(0, store.writeCount());
    }

    @Test
    public void gateTimeoutRemainsUnknownExceptionNotRejectedReply() {
        UserItemWriteGate neverRuns = new UserItemWriteGate(userId -> true,
                (userId, work) -> ResultConst.SUCCESS, 30L);
        Map<String, PeerCallHandler> handlers = handlers(exchangeService, "", neverRuns);

        ItemWriteUnknownException error = assertThrows(ItemWriteUnknownException.class,
                () -> call(handlers, request("ex-timeout", 7L,
                        row("currency", 1, 1), row("currency", 2, 1))));
        assertTrue(error.getMessage().contains("按原 commandId"));
        assertEquals(0, store.writeCount());
    }

    @Test
    public void badTokenAndMissingExchangeIdArePeerRejections() {
        Map<String, PeerCallHandler> guarded = handlers(exchangeService, "secret", inlineGate());
        PeerCallRejectedException tokenError = assertThrows(PeerCallRejectedException.class,
                () -> invoke(guarded, request("ex-1", 7L,
                        row("currency", 1, 1), row("currency", 2, 1)), "wrong"));
        assertEquals("BAD_TOKEN", tokenError.reason());

        Map<String, PeerCallHandler> open = handlers(exchangeService, "", inlineGate());
        PeerCallRejectedException idError = assertThrows(PeerCallRejectedException.class,
                () -> call(open, request(" ", 7L,
                        row("currency", 1, 1), row("currency", 2, 1))));
        assertEquals("BAD_REQUEST", idError.reason());
        assertTrue(idError.getMessage().contains("exchangeId"));
        assertEquals(0, store.writeCount());
    }

    @Test
    public void serviceMissingIsDeploymentFailure() {
        Map<String, PeerCallHandler> handlers = PeerItemExchangeOperation.bind(() -> null, "",
                inlineGate());
        PeerCallRejectedException error = assertThrows(PeerCallRejectedException.class,
                () -> call(handlers, request("ex-1", 7L,
                        row("currency", 1, 1), row("currency", 2, 1))));
        assertEquals("ITEM_SERVICE_NOT_AVAILABLE", error.reason());
    }

    @Test
    public void bindsOnlyExchangeOperation() {
        Map<String, PeerCallHandler> handlers = handlers(exchangeService, "", inlineGate());
        assertEquals(1, handlers.size());
        assertTrue(handlers.containsKey("user.item.exchange"));
        assertFalse(handlers.containsKey("user.item.grant"));
        assertEquals(UserItemCalls.OPERATION_EXCHANGE, PeerItemExchangeOperation.OPERATION);
    }

    private static Map<String, PeerCallHandler> handlers(UserItemExchangeService service,
                                                        String token, UserItemWriteGate gate) {
        return PeerItemExchangeOperation.bind(() -> service, token, gate);
    }

    /** 离线直接执行路径；在线 Actor 投递由 UserItemWriteGate 自己的用例覆盖。 */
    private static UserItemWriteGate inlineGate() {
        return new UserItemWriteGate(userId -> false, (userId, work) -> {
            work.run();
            return ResultConst.SUCCESS;
        }, 1_000L);
    }

    private static ItemExchangeRequest request(String exchangeId, long userId,
                                               ItemExchangeRequest.Row deduct,
                                               ItemExchangeRequest.Row grant) {
        return new ItemExchangeRequest(exchangeId, userId, List.of(deduct), List.of(grant));
    }

    private static ItemExchangeRequest.Row row(String type, int defineId, long amount) {
        return new ItemExchangeRequest.Row(type, defineId, amount);
    }

    private static ItemExchangeReply call(Map<String, PeerCallHandler> handlers,
                                          ItemExchangeRequest request) {
        return invoke(handlers, request, "");
    }

    private static ItemExchangeReply invoke(Map<String, PeerCallHandler> handlers,
                                            ItemExchangeRequest request, String token) {
        PeerCallHandler handler = handlers.get(UserItemCalls.OPERATION_EXCHANGE);
        Map<String, String> context = token.isEmpty() ? Map.of() : Map.of("token", token);
        ItemExchangeCodec codec = new ItemExchangeCodec();
        byte[] payload;
        try {
            payload = handler.handle(new PeerCall(UserItemCalls.OPERATION_EXCHANGE, context,
                    codec.encodeRequest(new Object[] {request}))).payload();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("处理器不应声明受检异常", e);
        }
        return (ItemExchangeReply) codec.decodeReply(payload);
    }

    private static final class FakeStore implements ItemStore {

        private final Map<String, Long> amounts = new LinkedHashMap<>();

        private final List<String> writes = new ArrayList<>();

        @Override
        public Map<Integer, Long> read(long userId, ItemType type) {
            Map<Integer, Long> result = new LinkedHashMap<>();
            String prefix = type.storageName() + "|";
            amounts.forEach((key, value) -> {
                if (key.startsWith(prefix)) {
                    result.put(Integer.parseInt(key.substring(prefix.length())), value);
                }
            });
            return result;
        }

        @Override
        public void add(long userId, ItemType type, int defineId, long amount) {
            amounts.merge(key(type, defineId), amount, Long::sum);
            writes.add("add:" + key(type, defineId) + ':' + amount);
        }

        @Override
        public boolean subtract(long userId, ItemType type, int defineId, long amount) {
            String key = key(type, defineId);
            long current = amounts.getOrDefault(key, 0L);
            if (current < amount) {
                return false;
            }
            amounts.put(key, current - amount);
            writes.add("subtract:" + key + ':' + amount);
            return true;
        }

        void put(ItemType type, int defineId, long amount) {
            amounts.put(key(type, defineId), amount);
        }

        long amount(ItemType type, int defineId) {
            return amounts.getOrDefault(key(type, defineId), 0L);
        }

        int writeCount() {
            return writes.size();
        }

        static String key(ItemType type, int defineId) {
            return type.storageName() + "|" + defineId;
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
        public void saveAll(List<Record> list) {
            list.forEach(this::save);
        }

        boolean contains(String commandId) {
            return records.containsKey(commandId);
        }

        int size() {
            return records.size();
        }
    }
}
