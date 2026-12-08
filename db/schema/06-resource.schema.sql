-- =====================================================================
-- 资源库：合服单元的运行期归属 / 租约（P1b）
--
-- 归属的**意图**仍然是 `ZoneResource.NodeId`（现有字段，见 05-resource.schema.sql）。
-- 本表只记「运行期谁在第几代持有、当前处于什么状态、租约何时到期」，用于：
--   1. 登录闸 / 写闸判断 DRAINING / FLUSHED / FENCED；
--   2. 防脑裂：OwnerEpoch 严格 +1，旧主迟到的写包可以被条件更新拒绝；
--   3. 观测：`placement_info` 的 state / epoch / leaseRemainingMs。
--
-- 三条硬约束（写错会静默出错）：
--   1. **一行一个合服单元（ZoneResourceId），不按用户**：同一单元内的区服共享
--      玩家库分片，归属只能整单元切；`userId` 只在运行时反查单元，不落表；
--   2. `OwnerEpoch` 是栅栏令牌，不是版本号：所有权每次变化必须严格 +1；
--   3. 没有本表的行 = 按 `ZoneResource.NodeId` 静态归属（ACTIVE / epoch=1 / 无租约）——
--      所以本表可以**逐步接入**：先建表不写行，行为与接入前完全一致。
--
-- 幂等：本文件可以重复执行。
-- 目标库由文件名决定（`06-resource` → `resource`），脚本里不写 USE。
-- =====================================================================

CREATE TABLE IF NOT EXISTS `game_unit_lease` (
  `ZoneResourceId`  INT             NOT NULL COMMENT '合服单元 id（= ZoneResource.ZoneResourceId）',
  `OwnerNodeId`     INT             NOT NULL COMMENT '当前持有节点 id；0 = 无主',
  `OwnerEpoch`      BIGINT UNSIGNED NOT NULL DEFAULT 1 COMMENT '栅栏令牌：换主严格 +1',
  `State`           VARCHAR(16)     NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE / DRAINING / FLUSHED / FENCED',
  `LeaseExpireAtMs` BIGINT          NOT NULL DEFAULT 0 COMMENT '租约到期时刻（毫秒）；0 = 不设租约',
  `UpdatedAtMs`     BIGINT          NOT NULL DEFAULT 0 COMMENT '最后一次状态变更时刻',
  PRIMARY KEY (`ZoneResourceId`),
  KEY `Idx_Owner` (`OwnerNodeId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='合服单元运行期归属/租约；意图仍以 ZoneResource.NodeId 为准，本表只记状态与代次';
