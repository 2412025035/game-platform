package com.zyd.game.gm.user;

import static com.zyd.game.gm.user.GmItemCommandTestSupport.oneRow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import com.zyd.game.gm.security.GmOperatorTable;
import com.zyd.game.gm.security.GmSecurityProperties;

/**
 * 审批动作的四条规则：不是发起人、过范围校验、摘要冻结、只有一个最终决定。
 *
 * <p>审批是「第二个人同意」的证据链。这些断言守的是「谁批的、批的是哪份载荷」，
 * 而不是某个返回值。
 */
class GmItemApprovalServiceTest {

    private final GmItemCommandTestSupport.FakeStore store = new GmItemCommandTestSupport.FakeStore();

    private final GmItemCommandTestSupport.FakeClient client = new GmItemCommandTestSupport.FakeClient();

    private final GmItemCommandTestSupport.FakeApprovalStore approvals =
            new GmItemCommandTestSupport.FakeApprovalStore();

    private final GmItemCommandTestSupport.FakeRuleStore rules = new GmItemCommandTestSupport.FakeRuleStore();

    private final AtomicLong now = new AtomicLong(1_000_000L);

    private GmItemApprovalService service() {
        GmItemGrantService grant = new GmItemGrantService(store, client, rules, approvals, true,
                now::get, () -> "cmd-1", 60_000L);
        return new GmItemApprovalService(store, approvals, grant, unrestrictedPolicy(), now::get);
    }

    private static GmItemScopePolicy unrestrictedPolicy() {
        return new GmItemScopePolicy(GmOperatorTable.from(new GmSecurityProperties(
                List.of(new GmSecurityProperties.Operator("alice", "{bcrypt}$2a$10$placeholder",
                        List.of("GM_OPERATOR"), null)), GmSecurityProperties.Cors.NONE)));
    }

    private void submitPending() {
        rules.rules = List.of(new GmApprovalRule(1, "currency", null, 100L, false, true));
        new GmItemGrantService(store, client, rules, approvals, true, now::get, () -> "cmd-1", 60_000L)
                .submit("alice", 7L, "GM_GRANT", oneRow());
    }

    @Test
    void approverCannotBeInitiator() {
        submitPending();

        GmApprovalException error = assertThrows(GmApprovalException.class,
                () -> service().approve("alice", "cmd-1", "同意"));

        assertEquals("APPROVAL_SELF_NOT_ALLOWED", error.reason());
        assertTrue(client.calls.isEmpty());
    }

    @Test
    void approveBySecondPersonDispatches() {
        submitPending();

        GmItemCommand result = service().approve("bob", "cmd-1", "同意");

        assertEquals(GmItemCommandStatus.COMMITTED, result.status());
        assertEquals(1, client.calls.size());
        GmItemApproval latest = approvals.findLatest("cmd-1").orElseThrow();
        assertEquals(GmItemApproval.Decision.APPROVED, latest.decision());
        assertEquals("bob", latest.approver());
        assertEquals(store.rows.get("cmd-1").payloadDigest(), latest.payloadDigest(),
                "审批行必须记录当时的载荷摘要");
    }

    @Test
    void rejectTerminatesCommandWithoutDispatch() {
        submitPending();

        GmItemCommand result = service().reject("bob", "cmd-1", "数量太大");

        assertEquals(GmItemCommandStatus.REJECTED, result.status());
        assertEquals("APPROVAL_DENIED", result.resultCode());
        assertTrue(client.calls.isEmpty(), "否决的命令不派发");
        assertEquals(GmItemApproval.Decision.DENIED, approvals.findLatest("cmd-1").orElseThrow().decision());
    }

    @Test
    void secondDecisionIsRejected() {
        submitPending();
        service().approve("bob", "cmd-1", "同意");

        GmApprovalException error = assertThrows(GmApprovalException.class,
                () -> service().reject("carol", "cmd-1", "反悔"));

        assertEquals("APPROVAL_ALREADY_DECIDED", error.reason());
        assertEquals(GmItemApproval.Decision.APPROVED, approvals.findLatest("cmd-1").orElseThrow().decision(),
                "先到的决定不能被后来的覆盖");
    }

    @Test
    void commandWithoutApprovalRequirementHasNothingToApprove() {
        GmItemGrantService grant = new GmItemGrantService(store, client, rules, approvals, false,
                now::get, () -> "cmd-1", 60_000L);
        grant.submit("alice", 7L, "GM_GRANT", oneRow());

        GmApprovalException error = assertThrows(GmApprovalException.class,
                () -> service().approve("bob", "cmd-1", "多余的一步"));

        assertEquals("APPROVAL_NOT_REQUIRED", error.reason());
    }

    @Test
    void approverMustPassScopePolicy() {
        submitPending();
        // 只允许 prop:9001 的策略：currency:1 不在范围内。
        GmItemScopePolicy restricted = new GmItemScopePolicy(GmOperatorTable.from(new GmSecurityProperties(
                List.of(new GmSecurityProperties.Operator("bob", "{bcrypt}$2a$10$placeholder",
                        List.of("GM_APPROVER"),
                        new GmSecurityProperties.ItemScope(List.of("prop"), List.of(9001), List.of()))),
                GmSecurityProperties.Cors.NONE)));
        GmItemGrantService grant = new GmItemGrantService(store, client, rules, approvals, true,
                now::get, () -> "cmd-1", 60_000L);

        GmItemScopeException error = assertThrows(GmItemScopeException.class,
                () -> new GmItemApprovalService(store, approvals, grant, restricted, now::get)
                        .approve("bob", "cmd-1", "同意"));

        assertEquals(GmItemScopePolicy.REASON_DENIED, error.reasonCode());
        assertTrue(approvals.findLatest("cmd-1").orElseThrow().decision() == GmItemApproval.Decision.PENDING,
                "越权的审批尝试不能留下最终决定");
    }

    @Test
    void unknownCommandIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> service().approve("bob", "nope", "同意"));
    }
}
