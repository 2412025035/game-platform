package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.Test;

import com.zyd.game.gameserver.constant.ResultConst;
import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemOverflowPolicy;
import com.zyd.game.misc.item.ItemOverflowRule;
import com.zyd.game.misc.item.ItemRef;
import com.zyd.game.misc.item.ItemResult;
import com.zyd.game.misc.item.ItemStorageMode;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.item.SimpleItemCatalog;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailDraft;
import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.useritem.ItemGrantRequest;
import com.zyd.game.rpc.useritem.ItemPreviewCodec;
import com.zyd.game.rpc.useritem.ItemPreviewReply;
import com.zyd.game.rpc.useritem.ItemPreviewRequest;
import com.zyd.game.rpc.useritem.UserItemCalls;

/**
 * 入站操作 {@code user.item.preview} 的行为：只读演算、数值与真实发放计划一致、越权/非法输入无副作用。
 */
public class PeerItemPreviewOperationTest {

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
            writes.add("subtract " + key(type, defineId) + "x" + amount);
            return false;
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

    /** currency 1：不限；5：上限 30 clamp；6：上限 30 reject；7：上限 30 mail；8：上限 10 convert→currency.1（10:1）。 */
    private static final SimpleItemCatalog CATALOG = SimpleItemCatalog.of(
            ItemDefine.unlimited(ItemType.CURRENCY, 1),
            new ItemDefine(ItemType.CURRENCY, 5, 30L, true),
            new ItemDefine(ItemType.CURRENCY, 6, 30L, true, ItemStorageMode.ROW, ItemOverflowRule.REJECT),
            new ItemDefine(ItemType.CURRENCY, 7, 30L, true, ItemStorageMode.ROW, ItemOverflowRule.MAIL),
            new ItemDefine(ItemType.CURRENCY, 8, 10L, true, ItemStorageMode.ROW,
                    new ItemOverflowRule(ItemOverflowPolicy.CONVERT,
                            new ItemRef(ItemType.CURRENCY, 1), 10L)),
            ItemDefine.unlimited(ItemType.PROP, 42));

    private final FakeStore balance = new FakeStore();

    private final List<String> mailDeliveries = new ArrayList<>();

    private final List<MailDraft> mailDrafts = new ArrayList<>();

    private final UserItemService service = new UserItemService(CATALOG, balance, null, null,
            () -> Optional.of((sourceCommandId, draft) -> {
                mailDeliveries.add(sourceCommandId);
                mailDrafts.add(draft);
                return Optional.of(1L);
            }));

    @Test
    public void bindsOnlyThePreviewOperation() {
        Map<String, PeerCallHandler> handlers = PeerItemPreviewOperation.bind(() -> service, "",
                inlineGate(), userId -> true);

        assertEquals(1, handlers.size());
        assertTrue(handlers.containsKey("user.item.preview"));
        assertEquals(UserItemCalls.OPERATION_PREVIEW, PeerItemPreviewOperation.OPERATION);
    }

    @Test
    public void onlineClampPreviewUsesCurrentBalanceAndWritesNothing() {
        balance.put(ItemType.CURRENCY, 5, 25L);

        ItemPreviewReply reply = call(handlersOnline(), request(7L, "GM_GRANT", row("currency", 5, 10)));

        assertEquals(ItemPreviewReply.OUTCOME_OK, reply.outcome());
        assertEquals("SUCCESS", reply.resultCode());
        assertEquals(7L, reply.userId());
        assertTrue(reply.online());
        assertEquals(ItemGrantRequest.PATH_INVENTORY, reply.deliveryPath());
        assertEquals("", reply.cacheInstanceId());
        assertEquals(0L, reply.cacheRevision());
        assertNotNull(reply.definitionDigest());
        assertEquals(64, reply.definitionDigest().length());

        assertEquals(1, reply.rows().size());
        ItemPreviewReply.Row row = reply.rows().get(0);
        assertEquals("currency", row.type());
        assertEquals(5, row.defineId());
        assertEquals(10L, row.requested());
        assertEquals("当前余额要反映真实持有量", 25L, row.currentAmount());
        assertEquals(5L, row.granted());
        assertEquals(5L, row.overflow());
        assertEquals("clamp", row.policy());
        assertEquals(0L, row.mailed());
        assertFalse(row.rejected());

        assertTrue("预览不能写余额", balance.writes.isEmpty());
        assertTrue("预览不能投递邮件", mailDeliveries.isEmpty());
    }

    @Test
    public void rejectAndConvertPreviewMatchPlanner() {
        balance.put(ItemType.CURRENCY, 6, 30L);
        balance.put(ItemType.CURRENCY, 8, 8L);

        ItemPreviewReply reply = call(handlersOnline(), request(7L, "GM_GRANT",
                row("currency", 6, 3), row("currency", 8, 25)));

        assertEquals(ItemPreviewReply.OUTCOME_OK, reply.outcome());
        assertEquals("reject 不能连坐同命令其它物品", "SUCCESS", reply.resultCode());
        assertEquals(2, reply.rows().size());

        ItemPreviewReply.Row rejected = reply.rows().get(0);
        assertEquals(6, rejected.defineId());
        assertEquals(3L, rejected.requested());
        assertEquals(30L, rejected.currentAmount());
        assertEquals(0L, rejected.granted());
        assertEquals(3L, rejected.overflow());
        assertEquals("reject", rejected.policy());
        assertTrue(rejected.rejected());
        assertNotNull(rejected.rejectReason());

        ItemPreviewReply.Row converted = reply.rows().get(1);
        assertEquals(8, converted.defineId());
        assertEquals(25L, converted.requested());
        assertEquals(8L, converted.currentAmount());
        assertEquals(2L, converted.granted());
        assertEquals(23L, converted.overflow());
        assertEquals("convert", converted.policy());
        assertEquals("currency", converted.convertedType());
        assertEquals(1, converted.convertedDefineId());
        assertEquals(2L, converted.convertedAmount());
        assertEquals(3L, converted.convertedRemainder());

        assertTrue("预览不能写余额", balance.writes.isEmpty());
        assertTrue("预览不能投递邮件", mailDeliveries.isEmpty());
    }

    @Test
    public void mailPolicyPreviewShowsOverflowToMailWithoutDelivering() {
        balance.put(ItemType.CURRENCY, 7, 28L);

        ItemPreviewReply reply = call(handlersOnline(), request(7L, "GM_GRANT", row("currency", 7, 25)));

        assertEquals(ItemPreviewReply.OUTCOME_OK, reply.outcome());
        ItemPreviewReply.Row row = reply.rows().get(0);
        assertEquals(28L, row.currentAmount());
        assertEquals(2L, row.granted());
        assertEquals(23L, row.overflow());
        assertEquals("mail", row.policy());
        assertEquals(23L, row.mailed());

        assertTrue("预览不能写余额", balance.writes.isEmpty());
        assertTrue("预览不能投递邮件", mailDeliveries.isEmpty());

        // 真实发放按同一份计划执行：入包 2、转邮件 23。
        assertEquals(ItemResult.SUCCESS, service.grant(ItemChangeContext.of(7L, "GM_GRANT", "cmd-mail-real",
                List.of(Item.of(ItemType.CURRENCY, 7, 25)))));
        assertEquals(30L, balance.amount(ItemType.CURRENCY, 7));
        assertEquals(1, mailDrafts.size());
        MailAttachment attachment = mailDrafts.get(0).attachments().get(0);
        assertEquals(row.mailed(), attachment.amount());
    }

    @Test
    public void previewMatchesRealGrantResult() {
        balance.put(ItemType.CURRENCY, 5, 25L);
        ItemPreviewReply reply = call(handlersOnline(), request(7L, "GM_GRANT", row("currency", 5, 10)));
        ItemPreviewReply.Row row = reply.rows().get(0);

        assertEquals(ItemResult.SUCCESS, service.grant(ItemChangeContext.of(7L, "GM_GRANT", "cmd-clamp-real",
                List.of(Item.of(ItemType.CURRENCY, 5, 10)))));

        assertEquals("真实发放的实发与预览一致", 30L, balance.amount(ItemType.CURRENCY, 5));
        assertEquals(row.requested(), row.granted() + row.overflow());
        assertEquals(5L, row.granted());
        assertEquals(5L, row.overflow());
    }

    @Test
    public void offlinePreviewReturnsAttachmentRowsAndNoFakeBalance() {
        balance.put(ItemType.CURRENCY, 1, 100L);

        ItemPreviewReply reply = call(handlersOffline(), request(7L, "GM_GRANT", row("currency", 1, 5)));

        assertEquals(ItemPreviewReply.OUTCOME_OK, reply.outcome());
        assertEquals("MAIL", reply.resultCode());
        assertFalse(reply.online());
        assertEquals(ItemGrantRequest.PATH_MAIL, reply.deliveryPath());
        assertEquals("", reply.cacheInstanceId());
        assertEquals(0L, reply.cacheRevision());
        assertEquals("", reply.definitionDigest());
        assertFalse("离线预览要提示领取时再演算", reply.mailNotice().isBlank());

        assertEquals(1, reply.rows().size());
        ItemPreviewReply.Row row = reply.rows().get(0);
        assertEquals(5L, row.requested());
        assertEquals("不伪造当前余额", 0L, row.currentAmount());
        assertEquals("不伪造入包实发", 0L, row.granted());
        assertEquals("不伪造溢出", 0L, row.overflow());
        assertEquals("MAIL", row.policy());

        assertTrue("离线预览不能写余额", balance.writes.isEmpty());
        assertTrue("离线预览不能投递邮件", mailDeliveries.isEmpty());
    }

    @Test
    public void serviceNotAssembledThrowsInsteadOfEmptyInventory() {
        Map<String, PeerCallHandler> handlers = PeerItemPreviewOperation.bind(() -> null, "",
                inlineGate(), userId -> true);

        try {
            call(handlers, request(7L, "GM_GRANT", row("currency", 1, 5)));
            fail("未装配物品服务不能回空背包");
        } catch (PeerCallRejectedException e) {
            assertEquals("ITEM_SERVICE_NOT_AVAILABLE", e.reason());
            assertTrue(e.getMessage().contains("未装配"));
        }
    }

    @Test
    public void invalidRequestsAreRejectedAsBadRequest() {
        List<ItemPreviewRequest> bad = List.of(
                new ItemPreviewRequest(0L, "GM_GRANT", List.of(new ItemPreviewRequest.Row("currency", 1, 1L))),
                new ItemPreviewRequest(7L, "GM_GRANT", List.of(new ItemPreviewRequest.Row("currency", 0, 1L))),
                new ItemPreviewRequest(7L, "GM_GRANT", List.of(new ItemPreviewRequest.Row("currency", 1, 0L))),
                new ItemPreviewRequest(7L, "GM_GRANT", List.of(new ItemPreviewRequest.Row("gold", 1, 1L))),
                new ItemPreviewRequest(7L, "gm grant", List.of(new ItemPreviewRequest.Row("currency", 1, 1L))));
        for (ItemPreviewRequest request : bad) {
            try {
                call(handlersOnline(), request);
                fail("非法预览请求必须拒绝：" + request);
            } catch (PeerCallRejectedException e) {
                assertEquals("非法输入应是 BAD_REQUEST（确定没执行），而不是 FAILED："
                        + e.getMessage(), "BAD_REQUEST", e.reason());
            }
        }
    }

    @Test
    public void emptyItemListCannotEvenBeEncoded() {
        ItemPreviewRequest empty = new ItemPreviewRequest(7L, "GM_GRANT", List.of());

        try {
            new ItemPreviewCodec().encodeRequest(new Object[] {empty});
            fail("空预览请求不该能编码");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("项数"));
        }
    }

    @Test
    public void wrongTokenIsRejected() {
        Map<String, PeerCallHandler> handlers = PeerItemPreviewOperation.bind(() -> service, "secret",
                inlineGate(), userId -> true);

        try {
            invoke(handlers, request(7L, "GM_GRANT", row("currency", 1, 1)), "wrong");
            fail("口令不匹配必须拒绝");
        } catch (PeerCallRejectedException e) {
            assertEquals("BAD_TOKEN", e.reason());
        }
        assertEquals(ItemPreviewReply.OUTCOME_OK,
                invoke(handlers, request(7L, "GM_GRANT", row("currency", 1, 1)), "secret").outcome());
    }

    private Map<String, PeerCallHandler> handlersOnline() {
        return PeerItemPreviewOperation.bind(() -> service, "", inlineGate(), userId -> true);
    }

    private Map<String, PeerCallHandler> handlersOffline() {
        return PeerItemPreviewOperation.bind(() -> service, "", inlineGate(), userId -> false);
    }

    private static UserItemWriteGate inlineGate() {
        return new UserItemWriteGate(userId -> false,
                (userId, work) -> {
                    work.run();
                    return ResultConst.SUCCESS;
                },
                1_000L);
    }

    private static ItemPreviewRequest request(long userId, String reason, ItemPreviewRequest.Row... rows) {
        return new ItemPreviewRequest(userId, reason, List.of(rows));
    }

    private static ItemPreviewRequest.Row row(String type, int defineId, long amount) {
        return new ItemPreviewRequest.Row(type, defineId, amount);
    }

    private static ItemPreviewReply call(Map<String, PeerCallHandler> handlers, ItemPreviewRequest request) {
        return invoke(handlers, request, "");
    }

    private static ItemPreviewReply invoke(Map<String, PeerCallHandler> handlers, ItemPreviewRequest request,
                                           String token) {
        PeerCallHandler handler = handlers.get(UserItemCalls.OPERATION_PREVIEW);
        Map<String, String> context = (token == null || token.isEmpty()) ? Map.of() : Map.of("token", token);
        ItemPreviewCodec codec = new ItemPreviewCodec();
        byte[] replyPayload;
        try {
            replyPayload = handler.handle(new PeerCall(UserItemCalls.OPERATION_PREVIEW, context,
                    codec.encodeRequest(new Object[] {request}))).payload();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("处理器抛了受检异常（契约不应声明 checked）", e);
        }
        return (ItemPreviewReply) codec.decodeReply(replyPayload);
    }
}
