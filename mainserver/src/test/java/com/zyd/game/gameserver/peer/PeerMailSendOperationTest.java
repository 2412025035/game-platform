package com.zyd.game.gameserver.peer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.util.Map;
import java.util.Optional;

import org.junit.Test;

import com.zyd.game.misc.mail.MailDeliveryConflictException;
import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.usermail.MailSendCalls;
import com.zyd.game.rpc.usermail.MailSendCodec;
import com.zyd.game.rpc.usermail.MailSendReply;
import com.zyd.game.rpc.usermail.MailSendRequest;

public class PeerMailSendOperationTest {

    private static MailSendRequest request() {
        return new MailSendRequest("k", 180000001L, "alice", "COMPENSATION", "SYSTEM",
                "t", "", "", System.currentTimeMillis() + 86_400_000L);
    }

    private static MailSendReply invoke(Map<String, PeerCallHandler> handlers, Map<String, String> context)
            throws Exception {
        PeerCallHandler handler = handlers.get(MailSendCalls.OPERATION);
        byte[] payload = new MailSendCodec().encodeRequest(new Object[] {request()});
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
}
