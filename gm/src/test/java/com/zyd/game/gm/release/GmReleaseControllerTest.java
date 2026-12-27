package com.zyd.game.gm.release;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.web.server.ResponseStatusException;

/**
 * 服务端发布接口的权限与审计：操作员只来自会话、匿名拒绝、紧急强切需二次确认、审计完整。
 */
class GmReleaseControllerTest {

    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochMilli(2_000L), ZoneOffset.UTC);

    @TempDir
    Path root;

    private ReleaseController controller() {
        return new ReleaseController(new ReleaseService(new FileReleaseStore(root.resolve("release")), CLOCK));
    }

    private static Authentication user(String name) {
        return new UsernamePasswordAuthenticationToken(name, "n/a",
                AuthorityUtils.createAuthorityList("ROLE_GM_OPERATOR"));
    }

    private static AnonymousAuthenticationToken anonymous() {
        return new AnonymousAuthenticationToken("key", "anonymousUser",
                AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"));
    }

    private static void assertHttp(HttpStatus expected, String fragment, Runnable action) {
        ResponseStatusException error = assertThrows(ResponseStatusException.class, action::run);
        assertEquals(expected, error.getStatusCode(), "状态码");
        assertTrue(error.getReason() != null && error.getReason().contains(fragment),
                "原因应包含 " + fragment + "，实际 " + error.getReason());
    }

    @Test
    void fullFlowUsesSessionOperatorAndWritesAudit() throws IOException {
        ReleaseController controller = controller();
        ReleaseRecord created = controller.create(new ReleaseController.CreateRequest("r-api", "default",
                "build-9", "cfg-3", "", "", List.of(11, 12, 13), List.of("warzone/2/0"), "发布"), user("alice"));
        assertEquals("alice", created.operator());
        assertEquals(ReleaseState.PREPARE, created.state());

        ReleaseRecord canary = controller.startCanary(created.id(),
                new ReleaseController.ActionRequest("首档"), user("bob"));
        assertEquals("bob", canary.operator());
        assertEquals(ReleaseState.CANARY, canary.state());

        controller.step(created.id(), new ReleaseController.ActionRequest("5%"), user("bob"));
        controller.step(created.id(), new ReleaseController.ActionRequest("25%"), user("bob"));
        controller.step(created.id(), new ReleaseController.ActionRequest("50%"), user("bob"));
        controller.promote(created.id(), new ReleaseController.ActionRequest("全量"), user("carol"));
        ReleaseRecord done = controller.complete(created.id(), new ReleaseController.ActionRequest("完成"), user("dave"));
        assertEquals(ReleaseState.DONE, done.state());

        ReleaseService.ReleaseDetail detail = controller.detail(created.id());
        assertEquals("dave", detail.release().operator());
        assertEquals(100, detail.stepPercent());
        assertTrue(detail.allowedActions().isEmpty());
        assertTrue(detail.audit().stream().anyMatch(entry -> entry.action().equals("CREATE")
                && entry.operator().equals("alice")));
        assertTrue(detail.audit().stream().anyMatch(entry -> entry.action().equals("COMPLETE")
                && entry.operator().equals("dave")));
        List<ReleaseRecord> list = controller.list();
        assertEquals(1, list.size());
        assertEquals(created.id(), list.get(0).id());
    }

    @Test
    void anonymousCannotWriteAndOperatorIsNeverTakenFromBody() {
        ReleaseController controller = controller();
        assertHttp(HttpStatus.FORBIDDEN, "操作员", () -> {
            try {
                controller.create(new ReleaseController.CreateRequest("r-api", "default", "", "", "", "",
                        List.of(1), List.of(), "匿名"), null);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        assertHttp(HttpStatus.FORBIDDEN, "操作员", () -> {
            try {
                controller.create(new ReleaseController.CreateRequest("r-api", "default", "", "", "", "",
                        List.of(1), List.of(), "匿名"), anonymous());
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
    }

    @Test
    void rollbackAndAbortRequireReason() throws IOException {
        ReleaseController controller = controller();
        long id = controller.create(new ReleaseController.CreateRequest("r-api", "default", "", "", "", "",
                List.of(1, 2, 3), List.of(), "发布"), user("alice")).id();
        controller.startCanary(id, new ReleaseController.ActionRequest("首档"), user("alice"));

        assertHttp(HttpStatus.BAD_REQUEST, "REASON_REQUIRED", () -> {
            try {
                controller.abort(id, new ReleaseController.ActionRequest(" "), user("alice"));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        assertHttp(HttpStatus.BAD_REQUEST, "REASON_REQUIRED", () -> {
            try {
                controller.rollback(id, new ReleaseController.ActionRequest(""), user("alice"));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        ReleaseRecord rolledBack = controller.rollback(id, new ReleaseController.ActionRequest("回滚"), user("alice"));
        assertEquals(ReleaseState.ROLLBACK, rolledBack.state());
    }

    @Test
    void forceHandoffRequiresConfirmAndReason() throws IOException {
        ReleaseController controller = controller();
        long id = controller.create(new ReleaseController.CreateRequest("r-api", "default", "", "", "", "",
                List.of(1, 2, 3), List.of(), "发布"), user("alice")).id();
        controller.startCanary(id, new ReleaseController.ActionRequest("首档"), user("alice"));

        assertHttp(HttpStatus.BAD_REQUEST, "CONFIRM_REQUIRED", () -> {
            try {
                controller.forceHandoff(id, new ReleaseController.ForceHandoffRequest(3, null, "强切", false),
                        user("alice"));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        ReleaseRecord forced = controller.forceHandoff(id,
                new ReleaseController.ForceHandoffRequest(3, null, "紧急强切", true), user("ops"));
        assertTrue(forced.switchedUnits().contains(3));
        ReleaseService.ReleaseDetail detail = controller.detail(id);
        ReleaseAuditEntry last = detail.audit().get(detail.audit().size() - 1);
        assertEquals(ReleaseAuditAction.FORCE_HANDOFF.name(), last.action());
        assertEquals("ops", last.operator());
        assertEquals("紧急强切", last.reason());
    }

    @Test
    void disabledOrMissingTargetsAreReported() {
        ReleaseController controller = controller();
        assertHttp(HttpStatus.BAD_REQUEST, "releaseGroup", () -> {
            try {
                controller.create(null, user("alice"));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        assertHttp(HttpStatus.NOT_FOUND, "NOT_FOUND", () -> {
            try {
                controller.detail(42L);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
    }
}
