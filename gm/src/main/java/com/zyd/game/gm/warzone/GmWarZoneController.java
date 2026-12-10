package com.zyd.game.gm.warzone;

import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 战区工作台 REST（纯 API；页面在 {@code gm-web}）。
 *
 * <p><b>写操作的身份只来自认证会话</b>：{@code operator} 由 {@link Authentication} 产生，
 * 不接受请求体里的身份 —— 否则任何人填一个名字就能把操作记到别人头上。
 *
 * <p><b>状态码口径</b>：参数不合法 400；该版本没有承载方案 404；控制面拒绝（乐观锁冲突等）
 * 走 200 + 结论体（{@code published=false}）—— 冲突是可预期结果，不是服务故障。
 */
@RestController
@RequestMapping("/api/gm/warzone")
@ConditionalOnProperty(name = "gm.warzone.enabled", havingValue = "true")
public class GmWarZoneController {

    private final GmWarZoneService service;

    public GmWarZoneController(GmWarZoneService service) {
        this.service = service;
    }

    /** 最近发布的战区版本。 */
    @GetMapping("/{purpose}/versions")
    public List<GmWarZoneViews.WarZoneVersion> versions(@PathVariable("purpose") String purpose) {
        try {
            return service.versions(purpose);
        } catch (IllegalArgumentException e) {
            throw badRequest(e);
        }
    }

    /** 承载看板：方案 + 节点 + 租约。 */
    @GetMapping("/{purpose}/placement")
    public GmWarZoneViews.PlacementBoard board(@PathVariable("purpose") String purpose,
                                               @RequestParam("snapshotVersion") long snapshotVersion) {
        try {
            return service.board(purpose, snapshotVersion).orElseThrow(() -> new ResponseStatusException(
                    HttpStatus.NOT_FOUND, "该战区版本还没有承载方案（purpose=" + purpose
                    + " snapshotVersion=" + snapshotVersion + "）"));
        } catch (IllegalArgumentException e) {
            throw badRequest(e);
        }
    }

    /** 节点目录。 */
    @GetMapping("/nodes")
    public List<GmWarZoneViews.Node> nodes(@RequestParam(value = "pool", required = false) String pool) {
        try {
            return service.nodes(pool);
        } catch (IllegalArgumentException e) {
            throw badRequest(e);
        }
    }

    /** 某节点的租约。 */
    @GetMapping("/leases")
    public List<GmWarZoneViews.Lease> leases(@RequestParam("nodeId") String nodeId) {
        try {
            return service.leases(nodeId);
        } catch (IllegalArgumentException e) {
            throw badRequest(e);
        }
    }

    /** 发布承载方案。 */
    @PostMapping("/{purpose}/placement")
    public GmWarZoneViews.PublishOutcome publish(@PathVariable("purpose") String purpose,
                                                 @RequestBody GmWarZoneRequests.PublishPlacement request,
                                                 Authentication authentication) {
        try {
            return service.publish(purpose, request, requireOperator(authentication));
        } catch (IllegalArgumentException e) {
            throw badRequest(e);
        }
    }

    /** 手工切主（优雅）或应急强切（{@code force=true}）。 */
    @PostMapping("/{purpose}/{snapshotVersion}/shards/{groupIndex}/switchover")
    public GmWarZoneViews.SwitchoverOutcome switchover(@PathVariable("purpose") String purpose,
                                                       @PathVariable("snapshotVersion") long snapshotVersion,
                                                       @PathVariable("groupIndex") int groupIndex,
                                                       @RequestBody GmWarZoneRequests.Switchover request,
                                                       Authentication authentication) {
        try {
            return service.switchover(purpose, snapshotVersion, groupIndex, request,
                    requireOperator(authentication));
        } catch (IllegalArgumentException e) {
            throw badRequest(e);
        }
    }

    private static ResponseStatusException badRequest(IllegalArgumentException e) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
    }

    private static String requireOperator(Authentication authentication) {
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken
                || authentication.getName() == null
                || authentication.getName().isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "写操作必须由已认证的操作员发起（操作员进审计，不接受请求体里的身份）");
        }
        return authentication.getName();
    }
}
