package com.zyd.game.gm.warzone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.web.server.ResponseStatusException;

import com.zyd.game.misc.warzone.placement.GroupPlacement;
import com.zyd.game.misc.warzone.placement.PlacementSnapshot;

/**
 * 控制器边界：身份只来自认证会话、参数错 400、没有方案 404、冲突走 200。
 *
 * <p>这几条都是「出错时页面看到什么」的问题：把冲突映射成 5xx，运维会以为控制面挂了；
 * 把身份取自信封里的字段，审计里就会写着「某人批的」而其实不是他。
 */
class GmWarZoneControllerTest {

    private final FakeWarZoneControl control = new FakeWarZoneControl();

    private final GmWarZoneController controller = new GmWarZoneController(new GmWarZoneService(control, 10));

    private static UsernamePasswordAuthenticationToken alice() {
        return new UsernamePasswordAuthenticationToken("alice", "n/a",
                AuthorityUtils.createAuthorityList("ROLE_GM"));
    }

    private static void assertStatus(HttpStatus expected, Executable executable) {
        ResponseStatusException e = assertThrows(ResponseStatusException.class, executable);
        assertEquals(expected, e.getStatusCode());
    }

    @Test
    void versionsShouldRejectBlankPurposeAsBadRequest() {
        assertStatus(HttpStatus.BAD_REQUEST, () -> controller.versions(" "));
    }

    @Test
    void boardShouldReturnNotFoundWhenNoPlacementPublished() {
        assertStatus(HttpStatus.NOT_FOUND, () -> controller.board("activity_a", 7L));
    }

    @Test
    void boardShouldRejectNonPositiveSnapshotVersion() {
        assertStatus(HttpStatus.BAD_REQUEST, () -> controller.board("activity_a", 0L));
    }

    @Test
    void boardShouldReturnPlacementWhenPresent() {
        control.placement = new PlacementSnapshot("activity_a", 7L, 2L, 1L,
                List.of(new GroupPlacement(0, "cross-1", 1L)), "digest");

        GmWarZoneViews.PlacementBoard board = controller.board("activity_a", 7L);

        assertEquals(1, board.groups().size());
        assertEquals("cross-1", board.groups().get(0).ownerNodeId());
    }

    @Test
    void publishShouldTakeOperatorFromAuthenticationNotBody() {
        GmWarZoneViews.PublishOutcome outcome = controller.publish("activity_a",
                new GmWarZoneRequests.PublishPlacement(7L, 1L, 0L, false, "首版", List.of(
                        new GmWarZoneRequests.PublishPlacement.PlacementGroup(0, "cross-1", 1L))), alice());

        assertTrue(outcome.published());
        assertEquals("alice", control.publishedOperator);
    }

    @Test
    void publishShouldRejectAnonymousAndUnauthenticatedCallers() {
        GmWarZoneRequests.PublishPlacement request = new GmWarZoneRequests.PublishPlacement(7L, 1L, 0L, false,
                "理由", List.of(new GmWarZoneRequests.PublishPlacement.PlacementGroup(0, "cross-1", 1L)));
        assertStatus(HttpStatus.FORBIDDEN, () -> controller.publish("activity_a", request, null));
        assertStatus(HttpStatus.FORBIDDEN, () -> controller.publish("activity_a", request,
                new AnonymousAuthenticationToken("key", "anonymous",
                        AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"))));
        assertStatus(HttpStatus.FORBIDDEN, () -> controller.publish("activity_a", request,
                new UsernamePasswordAuthenticationToken(" ", "n/a",
                        AuthorityUtils.createAuthorityList("ROLE_GM"))));
    }

    @Test
    void publishShouldMapValidationFailureToBadRequest() {
        assertStatus(HttpStatus.BAD_REQUEST, () -> controller.publish("activity_a",
                new GmWarZoneRequests.PublishPlacement(7L, 1L, 0L, false, " ", List.of(
                        new GmWarZoneRequests.PublishPlacement.PlacementGroup(0, "cross-1", 1L))), alice()));
    }

    @Test
    void switchoverShouldPassPathVariablesAndRejectBadEpoch() {
        GmWarZoneViews.SwitchoverOutcome outcome = controller.switchover("activity_a", 7L, 1,
                new GmWarZoneRequests.Switchover(1L, "cross-2", false, "扩缩容"), alice());
        assertTrue(outcome.accepted());
        assertEquals("cross-2", control.switchTarget);

        assertStatus(HttpStatus.BAD_REQUEST, () -> controller.switchover("activity_a", 7L, 1,
                new GmWarZoneRequests.Switchover(0L, "cross-2", false, "扩缩容"), alice()));
        assertStatus(HttpStatus.BAD_REQUEST, () -> controller.switchover("activity_a", 7L, -1,
                new GmWarZoneRequests.Switchover(1L, "cross-2", false, "扩缩容"), alice()));
    }

    @Test
    void switchoverShouldRejectAnonymousCaller() {
        assertStatus(HttpStatus.FORBIDDEN, () -> controller.switchover("activity_a", 7L, 0,
                new GmWarZoneRequests.Switchover(1L, "cross-2", false, "理由"), null));
    }

    @Test
    void leasesShouldRejectBlankNodeId() {
        assertStatus(HttpStatus.BAD_REQUEST, () -> controller.leases(" "));
    }

    @Test
    void nodesShouldPassPoolThrough() {
        assertTrue(controller.nodes(null).isEmpty());
        assertTrue(controller.nodes("default").isEmpty());
    }
}
