package com.zyd.game.gm.user;

import static com.zyd.game.gm.user.GmItemCommandTestSupport.oneRow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.web.server.ResponseStatusException;

import com.zyd.game.gm.security.GmOperatorTable;
import com.zyd.game.gm.security.GmSecurityProperties;

/**
 * 发放入口的三条边界：操作员来自认证会话、业务拒绝是 200、依赖不可用是 503。
 *
 * <p>最要紧的一条是<b>操作员不能来自请求体</b>：请求体里的身份不可信，
 * 记错了就等于「审计里写着某人批的，而其实不是他」。
 */
class GmItemCommandControllerTest {

    private final GmItemCommandTestSupport.FakeStore store = new GmItemCommandTestSupport.FakeStore();

    private final GmItemCommandTestSupport.FakeClient client = new GmItemCommandTestSupport.FakeClient();

    private final GmItemCommandTestSupport.FakePreviewClient previewClient =
            new GmItemCommandTestSupport.FakePreviewClient();

    private final GmItemCommandTestSupport.FakeApprovalStore approvals =
            new GmItemCommandTestSupport.FakeApprovalStore();

    private final GmItemCommandTestSupport.FakeRuleStore rules = new GmItemCommandTestSupport.FakeRuleStore();

    private final AtomicLong now = new AtomicLong(1_000_000L);

    private GmItemGrantService service() {
        return new GmItemGrantService(store, client, rules, approvals, false,
                now::get, () -> "cmd-1", 60_000L, previewClient);
    }

    private GmItemCommandController controller() {
        return new GmItemCommandController(service(), unrestrictedPolicy());
    }

    /** 测试用：一个不受发放范围限制的操作员表（只关心 role/scope 结构，不关心口令强度）。 */
    private static GmItemScopePolicy unrestrictedPolicy() {
        return new GmItemScopePolicy(GmOperatorTable.from(new GmSecurityProperties(
                List.of(new GmSecurityProperties.Operator("alice", "{bcrypt}$2a$10$placeholder",
                        List.of("GM_OPERATOR"), null)), GmSecurityProperties.Cors.NONE)));
    }

    /** 测试用：alice 只允许发 {@code prop} 种类、且 defineId 只允许 9001。 */
    private static GmItemScopePolicy restrictedPolicy() {
        return new GmItemScopePolicy(GmOperatorTable.from(new GmSecurityProperties(
                List.of(new GmSecurityProperties.Operator("alice", "{bcrypt}$2a$10$placeholder",
                        List.of("GM_OPERATOR"),
                        new GmSecurityProperties.ItemScope(List.of("prop"), List.of(9001), List.of()))),
                GmSecurityProperties.Cors.NONE)));
    }

    private static UsernamePasswordAuthenticationToken alice() {
        return new UsernamePasswordAuthenticationToken("alice", "n/a",
                AuthorityUtils.createAuthorityList("ROLE_GM"));
    }

    @Test
    void grantRequiresPreviewAndUsesOperatorFromAuthentication() {
        GmItemCommandController controller = controller();
        GmApprovalException oldEndpoint = assertThrows(GmApprovalException.class,
                () -> controller.grant(new GmItemGrantRequest(7L, "GM_GRANT", oneRow()), alice()));
        assertEquals("PREVIEW_REQUIRED", oldEndpoint.reason());

        GmItemPreview preview = controller.preview(new GmItemGrantRequest(7L, "GM_GRANT", oneRow()), alice());
        GmItemCommand view = controller.confirm(preview.commandId(),
                new GmItemCommandController.ConfirmRequest(preview.previewDigest()), alice());

        assertEquals(GmItemCommandStatus.COMMITTED, view.status());
        assertEquals("alice", view.operator(), "操作员必须来自认证会话");
        assertEquals("cmd-1", view.commandId());
        assertEquals(7L, client.users.get(0));
    }

    @Test
    void outOfScopeGrantIsDeniedBeforeAnythingIsStored() {
        GmItemCommandController controller = new GmItemCommandController(
                new GmItemGrantService(store, client, rules, approvals, false, now::get, () -> "cmd-1", 60_000L),
                restrictedPolicy());

        // oneRow() 是 currency:1x1，而白名单只允许 prop:9001 —— 必须被拒。
        GmItemScopeException error = assertThrows(GmItemScopeException.class,
                () -> controller.preview(new GmItemGrantRequest(7L, "GM_GRANT", oneRow()), alice()));

        assertEquals(GmItemScopePolicy.REASON_DENIED, error.reasonCode());
        assertTrue(error.getMessage().contains("prop") && error.getMessage().contains("9001"),
                "消息要给出允许范围，否则操作员只能逐个试：" + error.getMessage());
        assertTrue(store.rows.isEmpty(), "越权必须在产生副作用之前拦下：库里不该有命令");
        assertTrue(client.calls.isEmpty(), "没有派发就对了");

        ResponseEntity<GmUserItemController.UserItemError> response = controller.scopeDenied(error);
        assertEquals(403, response.getStatusCode().value(), "越权是 403，不是 400/503");
        assertEquals(GmItemScopePolicy.REASON_DENIED, response.getBody().reason());
    }

    @Test
    void confirmAndRetryCheckScopeForRestrictedOperators() {
        // 先让高权限操作员受理一条白名单外的命令（用不受限的 policy 受理）。
        GmItemCommandController unrestricted = controller();
        GmItemPreview preview = unrestricted.preview(
                new GmItemGrantRequest(7L, "GM_GRANT", oneRow()), alice());

        // 再用受限策略重建控制器：同一 operator 名，但白名单只允许 prop:9001。
        GmItemCommandController restricted = new GmItemCommandController(
                new GmItemGrantService(store, client, rules, approvals, false, now::get, () -> "cmd-1", 60_000L),
                restrictedPolicy());

        GmItemScopeException confirmDenied = assertThrows(GmItemScopeException.class,
                () -> restricted.confirm(preview.commandId(),
                        new GmItemCommandController.ConfirmRequest(preview.previewDigest()), alice()));
        assertEquals(GmItemScopePolicy.REASON_DENIED, confirmDenied.reasonCode());
        assertTrue(client.calls.isEmpty(), "越权确认不能派发");

        GmItemCommand accepted = unrestricted.confirm(preview.commandId(),
                new GmItemCommandController.ConfirmRequest(preview.previewDigest()), alice());
        assertEquals(GmItemCommandStatus.COMMITTED, accepted.status());

        GmItemScopeException error = assertThrows(GmItemScopeException.class,
                () -> restricted.retry(accepted.commandId(), alice()));
        assertEquals(GmItemScopePolicy.REASON_DENIED, error.reasonCode());
    }

    @Test
    void anonymousOrMissingAuthenticationIsForbidden() {
        AnonymousAuthenticationToken anonymous = new AnonymousAuthenticationToken("key", "anonymousUser",
                AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"));

        ResponseStatusException anonymousError = assertThrows(ResponseStatusException.class,
                () -> controller().grant(new GmItemGrantRequest(7L, "GM_GRANT", oneRow()), anonymous));
        assertEquals(403, anonymousError.getStatusCode().value());

        ResponseStatusException missingError = assertThrows(ResponseStatusException.class,
                () -> controller().grant(new GmItemGrantRequest(7L, "GM_GRANT", oneRow()), null));
        assertEquals(403, missingError.getStatusCode().value());

        assertTrue(client.calls.isEmpty(), "没有操作员就不该派发");
    }

    @Test
    void businessRejectionIsNotAnHttpError() {
        client.next = new GmItemGrantView("cmd-1", GmItemGrantView.OUTCOME_REJECTED, "EXCEED_LIMIT",
                "超出持有上限：currency:1x500", 0L);

        GmItemPreview preview = controller().preview(new GmItemGrantRequest(7L, "GM_GRANT", oneRow()), alice());
        GmItemCommand view = controller().confirm(preview.commandId(),
                new GmItemCommandController.ConfirmRequest(preview.previewDigest()), alice());

        assertEquals(GmItemCommandStatus.REJECTED, view.status(), "业务拒绝是正常结论，不是 4xx/5xx");
        assertEquals("EXCEED_LIMIT", view.resultCode());
    }

    @Test
    void unavailableStoreBecomes503() {
        GmItemCommandController controller = new GmItemCommandController(
                new GmItemGrantService(new UnavailableGmItemCommandStore(), client, rules, approvals, false,
                        now::get, () -> "cmd-1", 60_000L, previewClient),
                unrestrictedPolicy());

        UserItemUnavailableException error = assertThrows(UserItemUnavailableException.class,
                () -> controller.preview(new GmItemGrantRequest(7L, "GM_GRANT", oneRow()), alice()));
        ResponseEntity<GmUserItemController.UserItemError> response = controller.unavailable(error);

        assertEquals(503, response.getStatusCode().value(), "依赖不可用是 503，不是 500");
        assertEquals(UserItemUnavailableException.REASON_STORE_NOT_CONFIGURED, response.getBody().reason());
        assertTrue(response.getBody().message().contains("管理库"), response.getBody().message());
    }

    @Test
    void invalidRequestBecomes400() {
        ResponseEntity<GmUserItemController.UserItemError> response =
                controller().badRequest(new IllegalArgumentException("发放数量必须为正：0"));

        assertEquals(400, response.getStatusCode().value());
        assertEquals("BAD_REQUEST", response.getBody().reason());
    }

    @Test
    void unknownCommandIs404AndRetryDelegates() {
        GmItemCommandController controller = controller();

        ResponseStatusException notFound = assertThrows(ResponseStatusException.class,
                () -> controller.find("nope"));
        assertEquals(404, notFound.getStatusCode().value());

        GmItemPreview preview = controller.preview(new GmItemGrantRequest(7L, "GM_GRANT", oneRow()), alice());
        controller.confirm(preview.commandId(),
                new GmItemCommandController.ConfirmRequest(preview.previewDigest()), alice());
        assertEquals("cmd-1", controller.retry("cmd-1", alice()).commandId());
        assertEquals(1, client.calls.size(), "已提交的命令重试不会重发");
    }

    @Test
    void unfinishedListsAcceptedCommands() {
        client.nextError = new UserItemUnavailableException(
                UserItemUnavailableException.REASON_UNREACHABLE, "超时", null);
        GmItemCommandController controller = controller();
        GmItemPreview preview = controller.preview(new GmItemGrantRequest(7L, "GM_GRANT", oneRow()), alice());
        controller.confirm(preview.commandId(),
                new GmItemCommandController.ConfirmRequest(preview.previewDigest()), alice());

        List<GmItemCommand> pending = controller.unfinished(10);

        assertEquals(1, pending.size(), "未定案的命令要能被恢复流程看到");
        assertEquals(GmItemCommandStatus.UNKNOWN, pending.get(0).status());
    }

    @Test
    void approvalGateBecomes409() {
        rules.rules = List.of(new GmApprovalRule(1, "currency", null, 100L, false, true));
        GmItemCommandController controller = new GmItemCommandController(
                new GmItemGrantService(store, client, rules, approvals, true, now::get, () -> "cmd-1", 60_000L),
                unrestrictedPolicy());
        GmItemCommand accepted = GmItemCommand.accepted("cmd-1", "alice", 7L, "GM_GRANT",
                oneRow(), now.get());
        store.insert(accepted);
        approvals.insertPending(new GmItemApproval(0L, "cmd-1", GmItemApproval.Decision.PENDING,
                null, null, accepted.payloadDigest(), "rule 1", null, null, null, now.get(), null));

        GmApprovalException error = assertThrows(GmApprovalException.class,
                () -> controller.retry("cmd-1", alice()));
        ResponseEntity<GmUserItemController.UserItemError> response = controller.approvalConflict(error);

        assertEquals(409, response.getStatusCode().value(), "审批门禁是 409，不是 400/403/503");
        assertEquals("APPROVAL_PENDING", response.getBody().reason());
    }
}
