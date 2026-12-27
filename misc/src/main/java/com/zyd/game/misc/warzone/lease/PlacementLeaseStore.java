package com.zyd.game.misc.warzone.lease;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * <b>合服单元租约仓储（控制面权威写入口，M1 §4.1）</b>。
 *
 * <p>所有写操作都带 {@code WHERE OwnerEpoch = expectedEpoch} 的条件更新：
 * 并发切主只有一个能成功，其余返回 {@link PlacementLeaseException}（{@code EPOCH_CONFLICT} /
 * {@code STATE_CONFLICT} / {@code NOT_FOUND}）。每次成功迁移都追加审计流水。
 *
 * <p><b>数据面只写 {@code DRAINING → FLUSHED}</b>；控制面负责其余迁移
 * （begin-drain / complete-handoff / rollback / force-handoff / import-static）。
 */
public interface PlacementLeaseStore {

    Optional<UnitLease> find(int unitId);

    List<UnitLease> listAll();

    /** ACTIVE → DRAINING（条件：expectedEpoch + State='ACTIVE'）。 */
    UnitLease beginDrain(int unitId, long expectedEpoch, String operator, String reason);

    /** FLUSHED → ACTIVE（owner=targetOwnerNodeId，OwnerEpoch+1；条件：expectedEpoch + State='FLUSHED'）。 */
    UnitLease completeHandoff(int unitId, int targetOwnerNodeId, long expectedEpoch, String operator,
                              String reason);

    /** 等价于 complete-handoff 指回旧 owner（epoch+1；条件：expectedEpoch + State='FLUSHED'）。 */
    UnitLease rollback(int unitId, int targetOwnerNodeId, long expectedEpoch, String operator, String reason);

    /** 紧急强切：跳过 FLUSHED，直接 owner=targetOwnerNodeId 且 epoch+1（条件：expectedEpoch）。 */
    UnitLease forceHandoff(int unitId, int targetOwnerNodeId, long expectedEpoch, String operator, String reason);

    /**
     * 导入静态 {@code ZoneUnit.NodeId} 快照为初始 ACTIVE 行（epoch=1，已存在的行不覆盖）。
     *
     * @return 新插入的行数
     */
    int importStatic(Map<Integer, Integer> staticOwners, String operator, String reason);
}
