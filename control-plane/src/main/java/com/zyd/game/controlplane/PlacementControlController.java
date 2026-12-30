package com.zyd.game.controlplane;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.zyd.game.misc.warzone.lease.PlacementControlService;
import com.zyd.game.misc.warzone.lease.PlacementLeaseException;
import com.zyd.game.misc.warzone.lease.UnitLease;
import com.zyd.game.misc.warzone.lease.UnitRouteSpec;

/**
 * 合服单元归属控制面 HTTP 接口（M1 §4.1）。
 *
 * <table>
 * <caption>接口一览</caption>
 * <tr><th>方法</th><th>路径</th><th>作用</th></tr>
 * <tr><td>GET</td><td>{@code /control/units}</td><td>列出全部租约行</td></tr>
 * <tr><td>GET</td><td>{@code /control/units/{unitId}}</td><td>读单行归属</td></tr>
 * <tr><td>POST</td><td>{@code /control/units/{unitId}/begin-drain}</td><td>ACTIVE → DRAINING（条件 epoch）</td></tr>
 * <tr><td>POST</td><td>{@code /control/units/{unitId}/complete-handoff}</td><td>FLUSHED → ACTIVE（owner=target, epoch+1）</td></tr>
 * <tr><td>POST</td><td>{@code /control/units/{unitId}/rollback}</td><td>FLUSHED → ACTIVE（指回旧 owner, epoch+1）</td></tr>
 * <tr><td>POST</td><td>{@code /control/units/{unitId}/force-handoff}</td><td>紧急强切：跳过 FLUSHED（confirm=true + reason）</td></tr>
 * <tr><td>POST</td><td>{@code /control/units/import-static}</td><td>导入静态 NodeId 为初始 ACTIVE 行（已存在不覆盖）</td></tr>
 * </table>
 *
 * <p><b>错误码</b>：{@code NOT_FOUND} 404；{@code EPOCH_CONFLICT} / {@code STATE_CONFLICT} 409；
 * {@code BAD_INPUT} / {@code CONFIRM_REQUIRED} 400，响应体 {@code {code, message}}。
 *
 * <p><b>操作者</b>：优先取请求体 {@code operator}，缺省取 {@code X-Operator} 头；两者都无则 400。
 * 控制面默认只绑定回环地址（见 {@code application.yml}），不直接暴露公网。
 */
@RestController
@RequestMapping("/control/units")
public class PlacementControlController {

    private final PlacementControlService service;

    public PlacementControlController(PlacementControlService service) {
        this.service = service;
    }

    @GetMapping
    public List<UnitLease> list() {
        return service.list();
    }

    @GetMapping("/{unitId}")
    public UnitLease get(@PathVariable int unitId) {
        return service.get(unitId);
    }

    @PostMapping("/{unitId}/begin-drain")
    public UnitLease beginDrain(@PathVariable int unitId,
                                @RequestBody(required = false) BeginDrainRequest request,
                                @RequestHeader(value = "X-Operator", required = false) String headerOperator) {
        BeginDrainRequest body = requireBody(request);
        return service.beginDrain(unitId, body.expectedEpoch(), body.reason(), operator(body.operator(), headerOperator));
    }

    @PostMapping("/{unitId}/complete-handoff")
    public UnitLease completeHandoff(@PathVariable int unitId,
                                     @RequestBody(required = false) HandoffRequest request,
                                     @RequestHeader(value = "X-Operator", required = false) String headerOperator) {
        HandoffRequest body = requireBody(request);
        return service.completeHandoff(unitId, body.targetOwnerNodeId(), body.expectedEpoch(),
                routeSpec(body.releaseGroup(), body.minClientAsset(), body.minClientVersion()),
                body.reason(), operator(body.operator(), headerOperator));
    }

    @PostMapping("/{unitId}/rollback")
    public UnitLease rollback(@PathVariable int unitId,
                              @RequestBody(required = false) HandoffRequest request,
                              @RequestHeader(value = "X-Operator", required = false) String headerOperator) {
        HandoffRequest body = requireBody(request);
        return service.rollback(unitId, body.targetOwnerNodeId(), body.expectedEpoch(),
                routeSpec(body.releaseGroup(), body.minClientAsset(), body.minClientVersion()),
                body.reason(), operator(body.operator(), headerOperator));
    }

    @PostMapping("/{unitId}/force-handoff")
    public UnitLease forceHandoff(@PathVariable int unitId,
                                  @RequestBody(required = false) ForceHandoffRequest request,
                                  @RequestHeader(value = "X-Operator", required = false) String headerOperator) {
        ForceHandoffRequest body = requireBody(request);
        return service.forceHandoff(unitId, body.targetOwnerNodeId(), body.expectedEpoch(),
                routeSpec(body.releaseGroup(), body.minClientAsset(), body.minClientVersion()),
                body.reason(), operator(body.operator(), headerOperator), body.confirm());
    }

    @PostMapping("/import-static")
    public Map<String, Object> importStatic(@RequestBody(required = false) ImportStaticRequest request,
                                            @RequestHeader(value = "X-Operator", required = false) String headerOperator) {
        ImportStaticRequest body = requireBody(request);
        Map<Integer, Integer> owners = new LinkedHashMap<>();
        if (body.units() != null) {
            for (UnitOwner unit : body.units()) {
                if (unit != null) {
                    owners.put(unit.unitId(), unit.ownerNodeId());
                }
            }
        }
        int imported = service.importStatic(owners,
                routeSpec(body.releaseGroup(), body.minClientAsset(), body.minClientVersion()),
                body.reason(), operator(body.operator(), headerOperator));
        return Map.of("imported", imported);
    }

    private static UnitRouteSpec routeSpec(String releaseGroup, String minClientAsset,
                                           String minClientVersion) {
        try {
            return new UnitRouteSpec(releaseGroup, minClientAsset, minClientVersion);
        } catch (IllegalArgumentException e) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.BAD_INPUT, e.getMessage());
        }
    }

    private static <T> T requireBody(T body) {
        if (body == null) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.BAD_INPUT, "缺少请求体");
        }
        return body;
    }

    private static String operator(String bodyOperator, String headerOperator) {
        if (bodyOperator != null && !bodyOperator.isBlank()) {
            return bodyOperator;
        }
        return headerOperator;
    }

    @ExceptionHandler(PlacementLeaseException.class)
    public ResponseEntity<ErrorBody> onLeaseError(PlacementLeaseException e) {
        HttpStatus status = switch (e.code()) {
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case EPOCH_CONFLICT, STATE_CONFLICT -> HttpStatus.CONFLICT;
            case BAD_INPUT, CONFIRM_REQUIRED -> HttpStatus.BAD_REQUEST;
        };
        return ResponseEntity.status(status).body(new ErrorBody(e.code().name(), e.getMessage()));
    }

    /** 错误响应体。 */
    public record ErrorBody(String code, String message) {
    }

    /** begin-drain 请求体（body 口径见 M1 §4.1）。 */
    public record BeginDrainRequest(long expectedEpoch, String reason, String operator) {
    }

    /** complete-handoff / rollback 请求体（route 字段为同事务写入的目标进程组与客户端门槛）。 */
    public record HandoffRequest(int targetOwnerNodeId, long expectedEpoch, String reason, String operator,
                                 String releaseGroup, String minClientAsset, String minClientVersion) {
    }

    /** force-handoff 请求体（需审批/二次确认：confirm=true + reason 必填）。 */
    public record ForceHandoffRequest(int targetOwnerNodeId, long expectedEpoch, String reason, String operator,
                                      String releaseGroup, String minClientAsset, String minClientVersion,
                                      boolean confirm) {
    }

    /** import-static 请求体（一次性导入初始归属并写入版本化路由行）。 */
    public record ImportStaticRequest(List<UnitOwner> units, String reason, String operator,
                                      String releaseGroup, String minClientAsset, String minClientVersion) {
    }

    /** 静态归属项。 */
    public record UnitOwner(int unitId, int ownerNodeId) {
    }
}
