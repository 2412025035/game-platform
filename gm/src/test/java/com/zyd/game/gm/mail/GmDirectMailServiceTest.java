package com.zyd.game.gm.mail;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.zyd.game.gm.security.GmOperatorTable;
import com.zyd.game.gm.security.GmSecurityProperties;
import com.zyd.game.gm.user.GmItemScopeException;
import com.zyd.game.gm.user.GmItemScopePolicy;
import com.zyd.game.rpc.usermail.MailSendReply;
import com.zyd.game.rpc.usermail.MailSendRequest;

class GmDirectMailServiceTest {

    private static final String OP = "alice";
    private static final long NOW = 1_800_000_000_000L;
    private static final long DAY = 86_400_000L;

    private final List<MailSendRequest> calls = new ArrayList<>();

    private GmItemScopePolicy policy(GmSecurityProperties.ItemScope scope) {
        return new GmItemScopePolicy(GmOperatorTable.from(new GmSecurityProperties(
                List.of(new GmSecurityProperties.Operator(OP, "{bcrypt}x",
                        List.of("GM_OPERATOR"), scope)), GmSecurityProperties.Cors.NONE)));
    }

    private GmDirectMailService service(GmItemScopePolicy policy, GmMailSendClient client) {
        return new GmDirectMailService(client, policy, () -> NOW, () -> "key-fixed");
    }

    private GmDirectMailRequest request(String key, List<Long> users) {
        return new GmDirectMailRequest(key, users, "COMPENSATION", "标题", "正文",
                List.of(new GmMailView.Attachment("currency", 1, 50)), "COMPENSATION",
                NOW + DAY);
    }

    @Test
    void allRecipientsAreAuthorizedBeforeAnyRpc() {
        GmItemScopePolicy restricted = policy(new GmSecurityProperties.ItemScope(
                List.of("currency"), List.of(1), List.of(18)));
        GmDirectMailService service = service(restricted, req -> {
            calls.add(req);
            return MailSendReply.delivered(1L);
        });

        assertThrows(GmItemScopeException.class,
                () -> service.send(OP, request("k", List.of(18000001L, 19000001L))));
        assertTrue(calls.isEmpty(), "第二个收件人越权时，第一个也不应已经发出");
    }

    @Test
    void unknownIsPerRecipientAndKeepsRequestKeyAndExpiry() {
        GmDirectMailService service = service(policy(null), req -> {
            calls.add(req);
            if (req.userId() == 2L) {
                throw new GmMailSendUnknownException("timeout", null);
            }
            return MailSendReply.delivered(10L);
        });

        GmDirectMailView view = service.send(OP, request("same-key", List.of(1L, 2L, 1L)));

        assertEquals(List.of(1L, 2L), calls.stream().map(MailSendRequest::userId).toList(),
                "重复 userId 去重并保持顺序");
        assertEquals("same-key", view.requestKey());
        assertEquals(NOW + DAY, view.expireAtMs());
        assertEquals("UNKNOWN", view.results().get(1).outcome());
        assertEquals("gm:same-key:1", calls.get(0).sourceCommandId());
        assertEquals(NOW + DAY, calls.get(0).expireAtMs());
    }

    @Test
    void invalidTitleFailsBeforeRpc() {
        GmDirectMailService service = service(policy(null), req -> {
            calls.add(req);
            return MailSendReply.delivered(1L);
        });
        GmDirectMailRequest bad = new GmDirectMailRequest("k", List.of(1L), "SYSTEM", " ", "",
                List.of(), "GM_GRANT", NOW + DAY);
        assertThrows(IllegalArgumentException.class, () -> service.send(OP, bad));
        assertTrue(calls.isEmpty());
    }
}
