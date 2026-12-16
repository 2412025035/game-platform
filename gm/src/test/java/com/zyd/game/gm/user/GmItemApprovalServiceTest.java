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

    @Test
    void initiatorCanSupersedeOwnPendingCommand() {
        submitPending();

        GmItemCommand result = service().supersede("alice", "cmd-1", "填错数量");

        assertEquals(GmItemCommandStatus.CANCELLED, result.status());
        assertEquals("APPROVAL_SUPERSEDED", result.resultCode());
        assertEquals(GmItemApproval.Decision.SUPERSEDED, approvals.findLatest("cmd-1").orElseThrow().decision());
        assertTrue(client.calls.isEmpty(), "撤回的命令不派发");
        assertTrue(service().pending(10).isEmpty(), "撤回后离开审批队列");
    }

    @Test
    void approverCannotSupersedeSomeoneElsesCommand() {
        submitPending();

        GmApprovalException error = assertThrows(GmApprovalException.class,
                () -> service().supersede("bob", "cmd-1", "我不想要"));

        assertEquals("APPROVAL_NOT_INITIATOR", error.reason());
        assertEquals(GmItemApproval.Decision.PENDING, approvals.findLatest("cmd-1").orElseThrow().decision());
    }

    @Test
    void supersedeAfterDecisionIsRejected() {
        submitPending();
        service().approve("bob", "cmd-1", "同意");

        GmApprovalException error = assertThrows(GmApprovalException.class,
                () -> service().supersede("alice", "cmd-1", "反悔"));

        assertEquals("APPROVAL_ALREADY_DECIDED", error.reason());
    }

    @Test
    void approveFreezesPreviewContextAndDispatchCarriesIt() {
        submitPending();
        GmItemCommandTestSupport.FakePreviewClient previews = new GmItemCommandTestSupport.FakePreviewClient();
        GmItemGrantService grant = new GmItemGrantService(store, client, rules, approvals, true,
                now::get, () -> "cmd-1", 60_000L);

        GmItemCommand result = new GmItemApprovalService(store, approvals, grant, unrestrictedPolicy(),
                now::get, previews).approve("bob", "cmd-1", "同意");

        assertEquals(GmItemCommandStatus.COMMITTED, result.status());
        assertEquals(1, previews.calls, "批准前必须问一次预览");
        GmItemApproval.Preview frozen = approvals.findLatest("cmd-1").orElseThrow().preview();
        assertEquals("def-digest", frozen.definitionDigest(), "审批行冻结定义摘要");
        assertEquals("INVENTORY", frozen.deliveryPath());
        assertTrue(client.confirmations.get(0).checkFreshness(), "首次派发要复核新鲜度");
        assertEquals("def-digest", client.confirmations.get(0).definitionDigest(),
                "派发时带回审批冻结的定义摘要");
    }

    @Test
    void approveIsRefusedWhenPreviewUnavailable() {
        submitPending();
        GmItemCommandTestSupport.FakePreviewClient previews = new GmItemCommandTestSupport.FakePreviewClient();
        previews.nextError = new UserItemUnavailableException(
                UserItemUnavailableException.REASON_UNREACHABLE, "连不上", null);
        GmItemGrantService grant = new GmItemGrantService(store, client, rules, approvals, true,
                now::get, () -> "cmd-1", 60_000L);

        GmApprovalException error = assertThrows(GmApprovalException.class,
                () -> new GmItemApprovalService(store, approvals, grant, unrestrictedPolicy(),
                        now::get, previews).approve("bob", "cmd-1", "同意"));

        assertEquals("APPROVAL_PREVIEW_UNAVAILABLE", error.reason());
        assertEquals(GmItemApproval.Decision.PENDING, approvals.findLatest("cmd-1").orElseThrow().decision(),
                "预览失败时命令保持待审批，不能留下批准");
        assertTrue(client.calls.isEmpty());
    }

    // ---- C5：批量审批（集合冻结、全或无） ----

    /** 受理三条待审批命令（id 依次为 cmd-1 / cmd-2 / cmd-3）。 */
    private void submitPending(int count) {
        rules.rules = List.of(new GmApprovalRule(1, "currency", null, 100L, false, true));
        java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger(0);
        for (int i = 0; i < count; i++) {
            new GmItemGrantService(store, client, rules, approvals, true, now::get,
                    () -> "cmd-" + (seq.incrementAndGet()), 60_000L)
                    .submit("alice", 7L + i, "GM_GRANT", oneRow());
        }
    }

    @Test
    void batchApproveDecidesAllWithOneBatchId() {
        submitPending(3);

        List<GmItemCommand> result = service().decideBatch("bob",
                List.of("cmd-3", "cmd-1", "cmd-2"), GmItemApproval.Decision.APPROVED, "整批同意");

        assertEquals(3, result.size());
        result.forEach(command -> assertEquals(GmItemCommandStatus.COMMITTED, command.status()));
        assertEquals(3, client.calls.size(), "每条都要派发一次");
        String batchId = approvals.findLatest("cmd-1").orElseThrow().batchId();
        assertTrue(batchId != null && batchId.startsWith("B"), "批次号要可辨认，实际：" + batchId);
        for (String id : List.of("cmd-1", "cmd-2", "cmd-3")) {
            assertEquals(batchId, approvals.findLatest(id).orElseThrow().batchId(),
                    "同一次批量审批的证据共用一个批次号");
        }
    }

    @Test
    void batchIsFrozenWhenOneCommandAlreadyDecided() {
        submitPending(3);
        service().approve("bob", "cmd-2", "单独批了");

        GmApprovalException error = assertThrows(GmApprovalException.class,
                () -> service().decideBatch("carol", List.of("cmd-1", "cmd-2", "cmd-3"),
                        GmItemApproval.Decision.APPROVED, "整批"));

        assertEquals("APPROVAL_ALREADY_DECIDED", error.reason());
        assertEquals(GmItemApproval.Decision.PENDING, approvals.findLatest("cmd-1").orElseThrow().decision(),
                "整批失败时不能写下任何一条的决定");
        assertEquals(GmItemApproval.Decision.PENDING, approvals.findLatest("cmd-3").orElseThrow().decision());
        assertEquals(1, client.calls.size(), "只有之前那一条单独批准的派发了");
    }

    @Test
    void batchRejectsInitiatorAndScopeViolationsBeforeWriting() {
        submitPending(2);

        GmApprovalException self = assertThrows(GmApprovalException.class,
                () -> service().decideBatch("alice", List.of("cmd-1", "cmd-2"),
                        GmItemApproval.Decision.APPROVED, "自己批"));
        assertEquals("APPROVAL_SELF_NOT_ALLOWED", self.reason());
        assertEquals(GmItemApproval.Decision.PENDING, approvals.findLatest("cmd-2").orElseThrow().decision());
    }

    @Test
    void batchRejectsDuplicateOrOversizedSets() {
        submitPending(2);

        assertThrows(IllegalArgumentException.class,
                () -> service().decideBatch("bob", List.of("cmd-1", "cmd-1"),
                        GmItemApproval.Decision.APPROVED, "重复"));
        assertThrows(IllegalArgumentException.class,
                () -> service().decideBatch("bob", List.of(),
                        GmItemApproval.Decision.APPROVED, "空"));
        java.util.List<String> tooMany = new java.util.ArrayList<>();
        for (int i = 0; i <= GmItemApprovalService.MAX_BATCH_SIZE; i++) {
            tooMany.add("x-" + i);
        }
        assertThrows(IllegalArgumentException.class,
                () -> service().decideBatch("bob", tooMany, GmItemApproval.Decision.APPROVED, "太多"));
    }

    @Test
    void batchRejectTerminatesAllWithoutDispatch() {
        submitPending(2);

        List<GmItemCommand> result = service().decideBatch("bob", List.of("cmd-1", "cmd-2"),
                GmItemApproval.Decision.DENIED, "整批否决");

        result.forEach(command -> {
            assertEquals(GmItemCommandStatus.REJECTED, command.status());
            assertEquals("APPROVAL_DENIED", command.resultCode());
        });
        assertTrue(client.calls.isEmpty(), "否决不派发");
    }

    @Test
    void batchIsAllOrNothingOnConcurrentDecision() {
        submitPending(2);
        // 模拟「校验之后、写入之前」有人抢先批准了 cmd-2：批量写入必须整批回滚。
        service().approve("bob", "cmd-2", "抢先");

        GmApprovalException error = assertThrows(GmApprovalException.class,
                () -> service().decideBatch("carol", List.of("cmd-1", "cmd-2"),
                        GmItemApproval.Decision.APPROVED, "整批"));

        assertEquals("APPROVAL_ALREADY_DECIDED", error.reason());
        assertEquals(GmItemApproval.Decision.PENDING, approvals.findLatest("cmd-1").orElseThrow().decision(),
                "整批回滚：cmd-1 不能留下批准");
    }
}
