package com.zyd.game.gameserver.peer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.usermail.MailDeliverCodec;
import com.zyd.game.rpc.usermail.MailDeliverReply;
import com.zyd.game.rpc.usermail.MailDeliverRequest;

/**
 * 通道 A 入站：投递、幂等命中、邮箱未启用、请求非法、存储异常。
 */
public class PeerMailDeliverOperationTest {

    private static MailDeliverRequest request() {
        return new MailDeliverRequest(1001L, "cross:bargain:2026-W50:order-42:1001", "ACTIVITY",
                "砍价成功奖励", "恭喜", "currency:1:100", 0L);
    }

    private static MailDeliverReply invoke(java.util.function.Supplier<Optional<PeerMailDeliverOperation.Delivery>> delivery,
                                           MailDeliverRequest request) {
        Map<String, PeerCallHandler> handlers = PeerMailDeliverOperation.bind(delivery);
        PeerCallHandler handler = handlers.get(PeerMailDeliverOperation.OPERATION);
        assertTrue("登记表里没有 " + PeerMailDeliverOperation.OPERATION, handler != null);
        byte[] payload = new MailDeliverCodec().encodeRequest(new Object[] {request});
        byte[] replyPayload;
        try {
            replyPayload = handler.handle(new PeerCall(PeerMailDeliverOperation.OPERATION, Map.of(), payload))
                    .payload();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            // 与 PeerCallServer 口径一致：非业务异常折成运行期异常（→ FAILED）。
            throw new IllegalStateException(e);
        }
        return (MailDeliverReply) new MailDeliverCodec().decodeReply(replyPayload);
    }

    @Test
    public void firstDeliveryShouldReturnNewMailId() {
        AtomicLong nextId = new AtomicLong(10L);
        MailDeliverReply reply = invoke(() -> Optional.of((commandId, draft) -> {
            assertEquals("cross:bargain:2026-W50:order-42:1001", commandId);
            assertEquals(1001L, draft.userId());
            assertEquals("砍价成功奖励", draft.title());
            assertEquals(1, draft.attachments().size());
            return Optional.of(nextId.getAndIncrement());
        }), request());

        assertTrue(reply.delivered());
        assertEquals(10L, reply.mailId());
        assertEquals("OK", reply.reason());
    }

    @Test
    public void duplicateDeliveryShouldBeReportedAsDuplicateNotError() {
        MailDeliverReply reply = invoke(() -> Optional.of((commandId, draft) -> Optional.empty()), request());

        assertFalse(reply.delivered());
        assertEquals("DUPLICATE", reply.reason());
    }

    @Test
    public void mailboxDisabledShouldBeRetryableAndExplicit() {
        MailDeliverReply reply = invoke(Optional::empty, request());

        assertFalse(reply.delivered());
        assertEquals("MAIL_DISABLED", reply.reason());
    }

    @Test
    public void unknownMailTypeShouldBeBadRequest() {
        MailDeliverRequest bad = new MailDeliverRequest(1001L, "cmd", "NO_SUCH_TYPE", "t", "b", "", 0L);
        assertEquals("BAD_REQUEST", invoke(Optional::empty, bad).reason());
    }

    @Test
    public void malformedAttachmentsShouldBeBadRequest() {
        MailDeliverRequest bad = new MailDeliverRequest(1001L, "cmd", "ACTIVITY", "t", "b", "nonsense", 0L);
        MailDeliverReply reply = invoke(() -> Optional.of((commandId, draft) -> Optional.of(1L)), bad);
        assertEquals("BAD_REQUEST", reply.reason());
    }

    @Test
    public void expiryShouldDefaultToTheTypeDefault() {
        AtomicLong expire = new AtomicLong();
        invoke(() -> Optional.of((commandId, draft) -> {
            expire.set(draft.expireAtMs() - draft.createdAtMs());
            return Optional.of(1L);
        }), request());
        assertTrue("未给过期时刻时应按类型默认时长：" + expire.get(), expire.get() > 0);
    }

    @Test
    public void storageFailureShouldPropagateSoCallerRetriesWithSameKey() {
        try {
            invoke(() -> Optional.of((commandId, draft) -> {
                throw new IllegalStateException("分片库连不上");
            }), request());
            fail("存储异常必须抛出（→ FAILED）：吞掉会让调用方以为投递成功");
        } catch (IllegalStateException expected) {
            assertEquals("分片库连不上", expected.getMessage());
        }
    }

    @Test
    public void operationNameShouldMatchTheContract() {
        assertEquals("user.mail.deliver", PeerMailDeliverOperation.OPERATION);
        assertEquals(List.of("deliver"), List.copyOf(
                com.zyd.game.rpc.usermail.MailDeliverCalls.codecs().keySet()));
    }
}
