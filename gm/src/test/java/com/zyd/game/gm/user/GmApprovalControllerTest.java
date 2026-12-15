package com.zyd.game.gm.user;

import static com.zyd.game.gm.user.GmItemCommandTestSupport.oneRow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.web.server.ResponseStatusException;

import com.zyd.game.gm.security.GmOperatorTable;
import com.zyd.game.gm.security.GmSecurityProperties;

/**
 * 审批与规则接口的边界：身份来自会话、导入是整体替换、规则文件不合法时一行都不写。
 */
class GmApprovalControllerTest {

    private final GmItemCommandTestSupport.FakeStore store = new GmItemCommandTestSupport.FakeStore();

    private final GmItemCommandTestSupport.FakeClient client = new GmItemCommandTestSupport.FakeClient();

    private final GmItemCommandTestSupport.FakeApprovalStore approvals =
            new GmItemCommandTestSupport.FakeApprovalStore();

    private final GmItemCommandTestSupport.FakeRuleStore rules = new GmItemCommandTestSupport.FakeRuleStore();

    private final AtomicLong now = new AtomicLong(1_000_000L);

    private GmApprovalController controller() {
        GmItemGrantService grant = new GmItemGrantService(store, client, rules, approvals, true,
                now::get, () -> "cmd-1", 60_000L);
        GmItemApprovalService approvalService = new GmItemApprovalService(store, approvals, grant,
                unrestrictedPolicy(), now::get);
        return new GmApprovalController(approvalService, rules, null);
    }

    private static GmItemScopePolicy unrestrictedPolicy() {
        return new GmItemScopePolicy(GmOperatorTable.from(new GmSecurityProperties(
                List.of(new GmSecurityProperties.Operator("alice", "{bcrypt}$2a$10$placeholder",
                        List.of("GM_APPROVER"), null)), GmSecurityProperties.Cors.NONE)));
    }

    private static UsernamePasswordAuthenticationToken bob() {
        return new UsernamePasswordAuthenticationToken("bob", "n/a",
                AuthorityUtils.createAuthorityList("ROLE_GM_APPROVER"));
    }

    private void submitPending() {
        rules.rules = List.of(new GmApprovalRule(1, "currency", null, 100L, false, true));
        new GmItemGrantService(store, client, rules, approvals, true, now::get, () -> "cmd-1", 60_000L)
                .submit("alice", 7L, "GM_GRANT", oneRow());
    }

    @Test
    void approveUsesOperatorFromSession() {
        submitPending();

        GmItemCommand result = controller().approve("cmd-1", new GmApprovalController.ApprovalDecisionRequest("同意"), bob());

        assertEquals(GmItemCommandStatus.COMMITTED, result.status());
        assertEquals("bob", approvals.findLatest("cmd-1").orElseThrow().approver());
    }

    @Test
    void anonymousCannotApprove() {
        submitPending();
        AnonymousAuthenticationToken anonymous = new AnonymousAuthenticationToken("key", "anonymousUser",
                AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"));

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> controller().approve("cmd-1", null, anonymous));

        assertEquals(403, error.getStatusCode().value());
    }

    @Test
    void importReplacesRules() throws Exception {
        String text = "{\"itemType\":\"currency\",\"defineId\":null,\"amountAtLeast\":1000,"
                + "\"alwaysApprove\":false,\"enabled\":true}\n";

        List<GmApprovalRule> written = controller().importRules(null, text, bob(), null);

        assertEquals(1, written.size());
        assertEquals(1000L, written.get(0).amountAtLeast());
        assertEquals(1, rules.rules.size(), "整体替换而不是追加");
    }

    @Test
    void invalidImportWritesNothing() {
        rules.rules = List.of(new GmApprovalRule(1, "currency", null, 100L, false, true));

        assertThrows(IllegalArgumentException.class,
                () -> controller().importRules(null, "{\"itemType\":\"typo\"}\n", bob(), null));

        assertEquals(1, rules.rules.size(), "校验失败时一行都不写");
        assertEquals(100L, rules.rules.get(0).amountAtLeast());
    }

    @Test
    void importRequiresExactlyOneSource() {
        assertThrows(IllegalArgumentException.class, () -> controller().importRules(null, null, bob(), null));
    }

    @Test
    void exportReturnsJsonlOfCurrentRules() {
        rules.rules = List.of(new GmApprovalRule(1, "currency", null, 1000L, false, true));

        String body = controller().export().getBody();

        assertTrue(body.contains("\"itemType\":\"currency\""), body);
        assertTrue(body.endsWith("\n"), "每行一个对象，末尾带换行");
    }
}
