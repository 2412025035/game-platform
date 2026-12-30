package com.zyd.game.controlplane;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.zyd.game.misc.warzone.lease.PlacementControlService;
import com.zyd.game.misc.warzone.lease.PlacementLeaseException;
import com.zyd.game.misc.warzone.lease.PlacementLeaseStore;
import com.zyd.game.misc.warzone.lease.UnitLease;
import com.zyd.game.misc.warzone.lease.UnitLeaseState;
import com.zyd.game.misc.warzone.lease.UnitRouteSpec;

/**
 * 控制面 HTTP 入口的校验与错误码映射（不连库，用内存租约仓储）。
 */
class PlacementControlControllerTest {

    private static final class InMemoryLeaseStore implements PlacementLeaseStore {

        private static final UnitRouteSpec ROUTE = new UnitRouteSpec("r1", "b-shell-1", "1.0.0");

        private final Map<Integer, UnitLease> rows = new LinkedHashMap<>();

        private long now = 1_000L;

        private UnitLease require(int unitId) {
            UnitLease lease = rows.get(unitId);
            if (lease == null) {
                throw new PlacementLeaseException(PlacementLeaseException.Code.NOT_FOUND,
                        "单元 " + unitId + " 没有租约行");
            }
            return lease;
        }

        @Override
        public Optional<UnitLease> find(int unitId) {
            return Optional.ofNullable(rows.get(unitId));
        }

        @Override
        public List<UnitLease> listAll() {
            return List.copyOf(rows.values());
        }

        @Override
        public UnitLease beginDrain(int unitId, long expectedEpoch, String operator, String reason) {
            UnitLease lease = require(unitId);
            if (lease.ownerEpoch() != expectedEpoch) {
                throw new PlacementLeaseException(PlacementLeaseException.Code.EPOCH_CONFLICT, "epoch 不一致");
            }
            if (lease.state() != UnitLeaseState.ACTIVE) {
                throw new PlacementLeaseException(PlacementLeaseException.Code.STATE_CONFLICT, "不是 ACTIVE");
            }
            UnitLease next = new UnitLease(unitId, lease.ownerNodeId(), lease.ownerEpoch(),
                    UnitLeaseState.DRAINING, lease.leaseExpireAtMs(), ++now);
            rows.put(unitId, next);
            return next;
        }

        @Override
        public UnitLease completeHandoff(int unitId, int targetOwnerNodeId, long expectedEpoch,
                                         UnitRouteSpec routeSpec, String operator, String reason) {
            UnitLease lease = require(unitId);
            if (lease.ownerEpoch() != expectedEpoch) {
                throw new PlacementLeaseException(PlacementLeaseException.Code.EPOCH_CONFLICT, "epoch 不一致");
            }
            if (lease.state() != UnitLeaseState.FLUSHED) {
                throw new PlacementLeaseException(PlacementLeaseException.Code.STATE_CONFLICT, "不是 FLUSHED");
            }
            UnitLease next = new UnitLease(unitId, targetOwnerNodeId, lease.ownerEpoch() + 1,
                    UnitLeaseState.ACTIVE, 0L, ++now);
            rows.put(unitId, next);
            return next;
        }

        @Override
        public UnitLease rollback(int unitId, int targetOwnerNodeId, long expectedEpoch,
                                  UnitRouteSpec routeSpec, String operator, String reason) {
            return completeHandoff(unitId, targetOwnerNodeId, expectedEpoch, routeSpec, operator, reason);
        }

        @Override
        public UnitLease forceHandoff(int unitId, int targetOwnerNodeId, long expectedEpoch,
                                      UnitRouteSpec routeSpec, String operator, String reason) {
            UnitLease lease = require(unitId);
            if (lease.ownerEpoch() != expectedEpoch) {
                throw new PlacementLeaseException(PlacementLeaseException.Code.EPOCH_CONFLICT, "epoch 不一致");
            }
            UnitLease next = new UnitLease(unitId, targetOwnerNodeId, lease.ownerEpoch() + 1,
                    UnitLeaseState.ACTIVE, 0L, ++now);
            rows.put(unitId, next);
            return next;
        }

        @Override
        public int importStatic(Map<Integer, Integer> staticOwners, UnitRouteSpec routeSpec, String operator, String reason) {
            int inserted = 0;
            for (Map.Entry<Integer, Integer> entry : staticOwners.entrySet()) {
                if (!rows.containsKey(entry.getKey())) {
                    rows.put(entry.getKey(), new UnitLease(entry.getKey(), entry.getValue(), 1L,
                            UnitLeaseState.ACTIVE, 0L, ++now));
                    inserted++;
                }
            }
            return inserted;
        }

        void setFlushed(int unitId) {
            UnitLease lease = require(unitId);
            rows.put(unitId, new UnitLease(unitId, lease.ownerNodeId(), lease.ownerEpoch(),
                    UnitLeaseState.FLUSHED, lease.leaseExpireAtMs(), ++now));
        }
    }

    @Test
    void beginDrainThenCompleteHandoffAndRollback() {
        InMemoryLeaseStore store = new InMemoryLeaseStore();
        store.importStatic(Map.of(70, 1), InMemoryLeaseStore.ROUTE, "ops", "初始导入");
        PlacementControlController controller = new PlacementControlController(new PlacementControlService(store));

        assertEquals(1, controller.importStatic(
                new PlacementControlController.ImportStaticRequest(
                        List.of(new PlacementControlController.UnitOwner(71, 2)), "补导入", "ops",
                        "r1", "b-shell-1", "1.0.0"),
                null).get("imported"));
        assertEquals(UnitLeaseState.ACTIVE, controller.get(70).state());

        UnitLease draining = controller.beginDrain(70,
                new PlacementControlController.BeginDrainRequest(1L, "例行迁服", "alice"), null);
        assertEquals(UnitLeaseState.DRAINING, draining.state());

        store.setFlushed(70);
        UnitLease completed = controller.completeHandoff(70,
                new PlacementControlController.HandoffRequest(2, 1L, "切到 2 号", "bob",
                        "r1", "b-shell-1", "1.0.0"), null);
        assertEquals(2, completed.ownerNodeId());
        assertEquals(2L, completed.ownerEpoch());
        assertEquals(UnitLeaseState.ACTIVE, completed.state());

        // 回滚需要 FLUSHED；先排空并刷完，再指回旧 owner（epoch+1）
        controller.beginDrain(70, new PlacementControlController.BeginDrainRequest(2L, "准备回滚", "alice"), null);
        store.setFlushed(70);
        UnitLease rolledBack = controller.rollback(70,
                new PlacementControlController.HandoffRequest(1, 2L, "回滚旧主", "carol",
                        "r0", "b-shell-0", ""), null);
        assertEquals(1, rolledBack.ownerNodeId());
        assertEquals(3L, rolledBack.ownerEpoch());
    }

    @Test
    void epochConflictMapsTo409AndMissingUnitTo404() {
        InMemoryLeaseStore store = new InMemoryLeaseStore();
        store.importStatic(Map.of(70, 1), InMemoryLeaseStore.ROUTE, "ops", "初始导入");
        PlacementControlController controller = new PlacementControlController(new PlacementControlService(store));

        PlacementLeaseException conflict = assertThrows(PlacementLeaseException.class,
                () -> controller.beginDrain(70,
                        new PlacementControlController.BeginDrainRequest(9L, "过期代次", "alice"), null));
        assertEquals(PlacementLeaseException.Code.EPOCH_CONFLICT, conflict.code());
        ResponseEntity<PlacementControlController.ErrorBody> response = controller.onLeaseError(conflict);
        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals("EPOCH_CONFLICT", response.getBody().code());

        PlacementLeaseException missing = assertThrows(PlacementLeaseException.class,
                () -> controller.get(999));
        assertEquals(HttpStatus.NOT_FOUND, controller.onLeaseError(missing).getStatusCode());
    }

    @Test
    void forceHandoffNeedsConfirmAndOperatorFallbackFromHeader() {
        InMemoryLeaseStore store = new InMemoryLeaseStore();
        store.importStatic(Map.of(70, 1), InMemoryLeaseStore.ROUTE, "ops", "初始导入");
        PlacementControlController controller = new PlacementControlController(new PlacementControlService(store));

        PlacementLeaseException unconfirmed = assertThrows(PlacementLeaseException.class,
                () -> controller.forceHandoff(70,
                        new PlacementControlController.ForceHandoffRequest(2, 1L, "紧急强切", "alice",
                        "r1", "b-shell-1", "1.0.0", false),
                        null));
        assertEquals(PlacementLeaseException.Code.CONFIRM_REQUIRED, unconfirmed.code());
        assertEquals(HttpStatus.BAD_REQUEST, controller.onLeaseError(unconfirmed).getStatusCode());

        UnitLease forced = controller.forceHandoff(70,
                new PlacementControlController.ForceHandoffRequest(2, 1L, "紧急强切", null,
                        "r1", "b-shell-1", "1.0.0", true), "header-op");
        assertEquals(2, forced.ownerNodeId());
        assertEquals(2L, forced.ownerEpoch());

        // operator 缺失（body 与 header 都没有）→ 400
        PlacementLeaseException noOperator = assertThrows(PlacementLeaseException.class,
                () -> controller.beginDrain(70,
                        new PlacementControlController.BeginDrainRequest(2L, "缺操作者", null), null));
        assertEquals(PlacementLeaseException.Code.BAD_INPUT, noOperator.code());
        assertTrue(noOperator.getMessage().contains("operator"));
    }
}
