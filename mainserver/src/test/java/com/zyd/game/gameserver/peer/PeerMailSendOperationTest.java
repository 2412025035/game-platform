package com.zyd.game.gameserver.peer;

import com.zyd.game.misc.mail.MailDeliveryConflictException;
import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.usermail.MailSendCalls;
import com.zyd.game.rpc.usermail.MailSendCodec;
import com.zyd.game.rpc.usermail.MailSendReply;
import com.zyd.game.rpc.usermail.MailSendRequest;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.Assert.*;

public class PeerMailSendOperationTest {

    private static MailSendRequest request() {
        return request("SYSTEM", "");
    }

    private static MailSendRequest request(String mailType, String attachments) {
        return new MailSendRequest("k", 180000001L, "alice", "COMPENSATION", mailType,
                "t", "", attachments, System.currentTimeMillis() + 86_400_000L);
    }

    private static MailSendReply invoke(Map<String, PeerCallHandler> handlers, Map<String, String> context)
            throws Exception {
        return invoke(handlers, context, request());
    }

    private static MailSendReply invoke(Map<String, PeerCallHandler> handlers, Map<String, String> context,
                                        MailSendRequest request) throws Exception {
        PeerCallHandler handler = handlers.get(MailSendCalls.OPERATION);
        byte[] payload = new MailSendCodec().encodeRequest(new Object[]{request});
        byte[] reply = handler.handle(new PeerCall(MailSendCalls.OPERATION, context, payload)).payload();
        return (MailSendReply) new MailSendCodec().decodeReply(reply);
    }

    @Test
    public void tokenMustGuardSendOperation() throws Exception {
        Map<String, PeerCallHandler> handlers = PeerMailSendOperation.bind(Optional::empty, "secret");
        try {
            invoke(handlers, Map.of());
            fail("缺少 token 必须拒绝");
        } catch (PeerCallRejectedException expected) {
            assertEquals("BAD_TOKEN", expected.reason());
        }
    }

    @Test
    public void sourceConflictIsRejectedNotFailed() throws Exception {
        PeerMailSendOperation.Delivery delivery = (commandId, draft) -> {
            throw new MailDeliveryConflictException("conflict");
        };
        Map<String, PeerCallHandler> handlers = PeerMailSendOperation.bind(
                () -> Optional.of(delivery), "");
        MailSendReply reply = invoke(handlers, Map.of());
        assertEquals("SOURCE_CONFLICT", reply.reason());
    }

    @Test
    public void emptyCandidatesStillDeliverLocally() throws Exception {
        List<Long> consulted = new ArrayList<>();
        List<String> sent = new ArrayList<>();
        PeerMailSendForwarder forwarder = new PeerMailSendForwarder(
                userId -> false,
                userId -> {
                    consulted.add(userId);
                    return List.of();
                },
                (peer, req) -> {
                    sent.add(peer);
                    return MailSendReply.delivered(1L);
                });
        List<String> delivered = new ArrayList<>();
        Map<String, PeerCallHandler> handlers = PeerMailSendOperation.bind(
                () -> Optional.of((commandId, draft) -> {
                    delivered.add(commandId + "|" + draft.operator() + "|" + draft.reason()
                            + "|" + draft.title());
                    return Optional.of(3L);
                }), "", forwarder);

        MailSendReply reply = invoke(handlers, Map.of());

        assertTrue("空候选 = 归属本机，应落到本地投递：" + reply, reply.delivered());
        assertEquals("mailId 应来自本地投递", 3L, reply.mailId());
        assertEquals("路由应问过收件人", List.of(180000001L), consulted);
        assertTrue("空候选不应发到任何对端", sent.isEmpty());
        assertEquals("本地投递应按原请求字段生成草稿",
                List.of("gm:k:180000001|alice|COMPENSATION|t"), delivered);
    }

    @Test
    public void unknownMailTypeIsRejected() throws Exception {
        List<String> delivered = new ArrayList<>();
        List<String> forwarded = new ArrayList<>();
        PeerMailSendOperation.Forwarder recordingForwarder = request -> {
            forwarded.add(request.mailType());
            return Optional.empty();
        };
        Map<String, PeerCallHandler> handlers = PeerMailSendOperation.bind(
                () -> Optional.of((commandId, draft) -> {
                    delivered.add(commandId);
                    return Optional.of(1L);
                }), "", recordingForwarder);

        MailSendReply reply = invoke(handlers, Map.of(), request("NOPE", ""));

        assertEquals("未知邮件类型应回 BAD_REQUEST", "BAD_REQUEST", reply.reason());
        assertTrue("message 应指出未知邮件类型：" + reply.message(),
                reply.message().contains("未知邮件类型"));
        assertFalse("参数非法不得是投递成功", reply.delivered());
        assertTrue("入参校验应发生在转发之前，实际转发次数=" + forwarded.size(), forwarded.isEmpty());
        assertTrue("入参校验应发生在本地投递之前", delivered.isEmpty());
    }

    @Test
    public void malformedAttachmentsAreRejected() throws Exception {
        List<String> delivered = new ArrayList<>();
        List<String> forwarded = new ArrayList<>();
        PeerMailSendOperation.Forwarder recordingForwarder = request -> {
            forwarded.add(request.attachments());
            return Optional.empty();
        };
        Map<String, PeerCallHandler> handlers = PeerMailSendOperation.bind(
                () -> Optional.of((commandId, draft) -> {
                    delivered.add(commandId);
                    return Optional.of(1L);
                }), "", recordingForwarder);

        MailSendReply reply = invoke(handlers, Map.of(), request("COMPENSATION", "currency:abc"));

        assertEquals("附件文本解析失败应回 BAD_REQUEST", "BAD_REQUEST", reply.reason());
        assertTrue("message 应带附件串与段落说明：" + reply.message(),
                reply.message().contains("currency:abc") && reply.message().contains("三段"));
        assertFalse("参数非法不得是投递成功", reply.delivered());
        assertTrue("入参校验应发生在转发之前，实际转发次数=" + forwarded.size(), forwarded.isEmpty());
        assertTrue("入参校验应发生在本地投递之前", delivered.isEmpty());
    }
}
