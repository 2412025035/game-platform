-- =====================================================================
-- 资源库：合服单元的运行期归属 / 租约（P1b）
--
-- 归属的**意图**仍然是 `ZoneUnit.NodeId`（现有字段，见 05-resource.schema.sql）。
-- 本表只记「运行期谁在第几代持有、当前处于什么状态、租约何时到期」，用于：
--   1. 登录闸 / 写闸判断 DRAINING / FLUSHED / FENCED；
--   2. 防脑裂：OwnerEpoch 严格 +1，旧主迟到的写包可以被条件更新拒绝；
--   3. 观测：`placement_info` 的 state / epoch / leaseRemainingMs。
--
-- 三条硬约束（写错会静默出错）：
--   1. **一行一个合服单元（ZoneUnitId），不按用户**：同一单元内的区服共享
--      玩家库分片，归属只能整单元切；`userId` 只在运行时反查单元，不落表；
--   2. `OwnerEpoch` 是栅栏令牌，不是版本号：所有权每次变化必须严格 +1；
--   3. 归属权威只有控制面：每个合服单元在 `game_unit_lease` 与
--      `control_plane_unit_route` 里各有一行，缺失即 fail-closed（不存在静态目录回落）。
--
-- `control_plane_unit_route` 是登录网关唯一的路由来源（M2 终态动态快照）：
--   * `RouteVersion` 每次归属/门槛/状态变化 +1，登录网关据此观测与排障；
--   * `OwnerEpoch` / `State` 以同库 `game_unit_lease` 为准（同一事务维护），
--     登录网关读取两表 join 后的快照，不在路由表重复保存状态；
--   * `Held` 是 HOLD 快速拒绝标记（R1 共用定义），不改变租约归属；
--   * `MinClientAsset` / `MinClientVersion` 是登录期版本门槛（必填的 `MinClientAsset`
--     按 buildId 字典序比较，`MinClientVersion` 为空表示不限制版本）。
--
-- 幂等：本文件可以重复执行。
-- 目标库由文件名决定（`06-resource` → `resource`），脚本里不写 USE。
-- =====================================================================

CREATE TABLE IF NOT EXISTS `game_unit_lease` (
  `ZoneUnitId`      INT             NOT NULL COMMENT '合服单元 id（= ZoneUnit.ZoneUnitId）',
  `OwnerNodeId`     INT             NOT NULL COMMENT '当前持有节点 id；0 = 无主',
  `OwnerEpoch`      BIGINT UNSIGNED NOT NULL DEFAULT 1 COMMENT '栅栏令牌：换主严格 +1',
  `State`           VARCHAR(16)     NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE / DRAINING / FLUSHED / FENCED',
  `LeaseExpireAtMs` BIGINT          NOT NULL DEFAULT 0 COMMENT '租约到期时刻（毫秒）；0 = 不设租约',
  `UpdatedAtMs`     BIGINT          NOT NULL DEFAULT 0 COMMENT '最后一次状态变更时刻',
  PRIMARY KEY (`ZoneUnitId`),
  KEY `Idx_Owner` (`OwnerNodeId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='合服单元运行期归属/租约（控制面权威写；数据面只写 DRAINING→FLUSHED）';

CREATE TABLE IF NOT EXISTS `control_plane_unit_route` (
  `ZoneUnitId`       INT             NOT NULL COMMENT '合服单元 id（= game_unit_lease.ZoneUnitId）',
  `ReleaseGroup`     VARCHAR(64)     NOT NULL COMMENT '进程组（发布组）名',
  `PeerHostPort`     VARCHAR(64)     NOT NULL COMMENT 'owner 节点互调地址（与 nodeconfig.PeerHostPort 一致）',
  `MinClientAsset`   VARCHAR(128)    NOT NULL COMMENT '最低客户端外壳 build（按 buildId 字典序比较；必填）',
  `MinClientVersion` VARCHAR(64)     NOT NULL DEFAULT '' COMMENT '最低客户端版本（语义化版本；空 = 不限制版本）',
  `Held`             TINYINT(1)      NOT NULL DEFAULT 0 COMMENT 'HOLD 标记：登录/网关快速拒绝 SERVICE_HELD，不改租约归属',
  `RouteVersion`     BIGINT UNSIGNED NOT NULL DEFAULT 1 COMMENT '路由版本：每次归属/门槛/状态变化 +1',
  `TtlMs`            BIGINT          NOT NULL DEFAULT 180000 COMMENT '登录网关路由快照有效期（毫秒）；超期 fail-closed',
  `UpdatedAtMs`      BIGINT          NOT NULL DEFAULT 0 COMMENT '最后一次更新时刻',
  PRIMARY KEY (`ZoneUnitId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='控制面版本化路由快照：与 game_unit_lease 同事务维护，登录网关唯一路由权威';
