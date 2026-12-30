package com.zyd.game.misc.warzone.lease;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * <b>合服单元租约仓储（控制面权威写入口，M1 §4.1）</b>。
 *
 * <p>所有写操作都在<b>同一事务</b>内更新 {@code game_unit_lease} 与
 * {@code control_plane_unit_route}：租约的条件更新带 {@code WHERE OwnerEpoch = expectedEpoch}，
 * 路由行同步推进 {@code RouteVersion} 并写入目标进程组与门槛。任一路由写失败（缺行、缺
 * {@code nodeconfig} peer 等）整事务回滚，不出现「归属已切、路由未切」。
 *
 * <p>并发切主只有一个能成功，其余返回 {@link PlacementLeaseException}
 * （{@code EPOCH_CONFLICT} / {@code STATE_CONFLICT} / {@code NOT_FOUND}）。每次成功迁移都追加审计流水。
 *
 * <p><b>数据面只写 {@code DRAINING → FLUSHED}</b>；控制面负责其余迁移
 * （begin-drain / complete-handoff / rollback / force-handoff / import-static）。
 */
public interface PlacementLeaseStore {

    Optional<UnitLease> find(int unitId);

    List<UnitLease> listAll();

    /** ACTIVE → DRAINING（条件：expectedEpoch + State='ACTIVE'）；同事务推进路由版本。 */
    UnitLease beginDrain(int unitId, long expectedEpoch, String operator, String reason);

    /**
     * FLUSHED → ACTIVE（owner=targetOwnerNodeId，OwnerEpoch+1；条件：expectedEpoch + State='FLUSHED'）。
     * 同事务把路由指向目标 owner 的 {@code nodeconfig.PeerHostPort} 并写入 {@code routeSpec}。
     */
    UnitLease completeHandoff(int unitId, int targetOwnerNodeId, long expectedEpoch, UnitRouteSpec routeSpec,
                              String operator, String reason);

    /** 等价于 complete-handoff 指回旧 owner 所属的旧进程组（epoch+1；条件：expectedEpoch + State='FLUSHED'）。 */
    UnitLease rollback(int unitId, int targetOwnerNodeId, long expectedEpoch, UnitRouteSpec routeSpec,
                       String operator, String reason);

    /** 紧急强切：跳过 FLUSHED，直接 owner=targetOwnerNodeId 且 epoch+1（条件：expectedEpoch）。 */
    UnitLease forceHandoff(int unitId, int targetOwnerNodeId, long expectedEpoch, UnitRouteSpec routeSpec,
                           String operator, String reason);

    /**
     * 一次性导入初始归属：为每个静态单元插入 ACTIVE 租约行（epoch=1）与版本化路由行
     * （{@code RouteVersion=1}；已存在的行不覆盖）。
     *
     * @return 新插入的行数
     */
    int importStatic(Map<Integer, Integer> staticOwners, UnitRouteSpec routeSpec, String operator, String reason);
}
