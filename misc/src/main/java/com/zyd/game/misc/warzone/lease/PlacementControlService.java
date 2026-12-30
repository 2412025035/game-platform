package com.zyd.game.misc.warzone.lease;

import java.util.List;
import java.util.Map;

/**
 * 合服单元归属控制面服务（M1 §4.1）：统一校验 operator/reason/确认，再调用 {@link PlacementLeaseStore}。
 *
 * <p>控制面 HTTP 服务与 ops-toolkit CLI 都经过本服务，保证两条入口的校验与审计口径一致。
 */
public final class PlacementControlService {

    private final PlacementLeaseStore store;

    public PlacementControlService(PlacementLeaseStore store) {
        this.store = java.util.Objects.requireNonNull(store, "store");
    }

    public UnitLease get(int unitId) {
        requireUnit(unitId);
        return store.find(unitId).orElseThrow(() -> new PlacementLeaseException(
                PlacementLeaseException.Code.NOT_FOUND, "单元 " + unitId + " 没有租约行"));
    }

    public List<UnitLease> list() {
        return store.listAll();
    }

    public UnitLease beginDrain(int unitId, long expectedEpoch, String reason, String operator) {
        requireOperator(operator);
        requireReason(reason);
        return store.beginDrain(unitId, checkEpoch(expectedEpoch), operator.trim(), reason.trim());
    }

    public UnitLease completeHandoff(int unitId, int targetOwnerNodeId, long expectedEpoch,
                                     UnitRouteSpec routeSpec, String reason, String operator) {
        requireTarget(targetOwnerNodeId);
        requireRouteSpec(routeSpec);
        requireOperator(operator);
        return store.completeHandoff(unitId, targetOwnerNodeId, checkEpoch(expectedEpoch), routeSpec,
                operator.trim(), reasonOr(reason, "complete-handoff"));
    }

    public UnitLease rollback(int unitId, int targetOwnerNodeId, long expectedEpoch,
                              UnitRouteSpec routeSpec, String reason, String operator) {
        requireTarget(targetOwnerNodeId);
        requireRouteSpec(routeSpec);
        requireOperator(operator);
        requireReason(reason);
        return store.rollback(unitId, targetOwnerNodeId, checkEpoch(expectedEpoch), routeSpec,
                operator.trim(), reason.trim());
    }

    public UnitLease forceHandoff(int unitId, int targetOwnerNodeId, long expectedEpoch,
                                  UnitRouteSpec routeSpec, String reason, String operator, boolean confirm) {
        if (!confirm) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.CONFIRM_REQUIRED,
                    "紧急强切需二次确认（confirm=true）");
        }
        requireTarget(targetOwnerNodeId);
        requireRouteSpec(routeSpec);
        requireOperator(operator);
        requireReason(reason);
        return store.forceHandoff(unitId, targetOwnerNodeId, checkEpoch(expectedEpoch), routeSpec,
                operator.trim(), reason.trim());
    }

    public int importStatic(Map<Integer, Integer> staticOwners, UnitRouteSpec routeSpec, String reason,
                            String operator) {
        requireRouteSpec(routeSpec);
        requireOperator(operator);
        requireReason(reason);
        if (staticOwners == null || staticOwners.isEmpty()) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.BAD_INPUT,
                    "units 不能为空");
        }
        return store.importStatic(staticOwners, routeSpec, operator.trim(), reason.trim());
    }

    private static void requireRouteSpec(UnitRouteSpec routeSpec) {
        if (routeSpec == null) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.BAD_INPUT,
                    "releaseGroup / minClientAsset 等路由字段必填");
        }
    }

    private static void requireUnit(int unitId) {
        if (unitId <= 0) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.BAD_INPUT,
                    "unitId 必须为正：" + unitId);
        }
    }

    private static void requireTarget(int targetOwnerNodeId) {
        if (targetOwnerNodeId <= 0) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.BAD_INPUT,
                    "targetOwnerNodeId 必须为正：" + targetOwnerNodeId);
        }
    }

    private static void requireOperator(String operator) {
        if (operator == null || operator.isBlank()) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.BAD_INPUT, "operator 必填");
        }
    }

    private static void requireReason(String reason) {
        if (reason == null || reason.isBlank()) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.BAD_INPUT, "reason 必填");
        }
        if (reason.trim().length() > 200) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.BAD_INPUT, "reason 过长（最多 200 字）");
        }
    }

    private static long checkEpoch(long expectedEpoch) {
        if (expectedEpoch < 0) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.BAD_INPUT,
                    "expectedEpoch 不能为负：" + expectedEpoch);
        }
        return expectedEpoch;
    }

    private static String reasonOr(String reason, String fallback) {
        if (reason == null || reason.isBlank()) {
            return fallback;
        }
        String value = reason.trim();
        if (value.length() > 200) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.BAD_INPUT, "reason 过长（最多 200 字）");
        }
        return value;
    }
}
