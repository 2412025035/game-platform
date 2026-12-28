-- =====================================================================
-- 资源库：区服累计注册人数上限（L3，2026-12-26 加）
--
-- 语义（见 archive/plans/done/login-gateway-registration-limit-plan-2026-12-26.md）：
--   * `zone_register_counter`：按合服单元归集的**历史累计**注册人数；
--     删除角色不释放名额，合服/迁移只合并计数、不重算当前 userdata 行数；
--   * `zone_register_reservation`：建号幂等键 `(AccountId, ZoneUnitId)` 与
--     预留/确认状态机（0=PENDING 已占用幂等键尚未计数，1=RESERVED 已计数待确认，
--     2=CONFIRMED 角色已创建）。并发/重试只有真正新建分支消耗名额；
--   * 唯一写入者是 `mainserver` 的 `user.resolveOrCreate` 新建路径；
--     `loginserver` 只读 `zone_register_counter` 生成 `/zones` 满员快照；
--   * 减计数只用于建号失败/并发冲突的补偿，且必须先从状态 0/1 释放预留；
--     补偿与预留确认之间的崩溃由对账脚本按 account2zone 修复（只允许补记/回退未建号预留）。
--
-- 幂等：本文件可以重复执行。
-- 目标库由文件名决定（`07-resource` → `resource`），脚本里不写 USE。
-- =====================================================================

CREATE TABLE IF NOT EXISTS `zone_register_counter` (
  `ZoneUnitId`    INT UNSIGNED    NOT NULL COMMENT '合服单元 id（= ZoneUnit.ZoneUnitId）',
  `RegisterCount` BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '历史累计注册人数（含已删除角色）',
  `UpdatedAtMs`   BIGINT          NOT NULL DEFAULT 0 COMMENT '最后一次变更时刻（毫秒）',
  PRIMARY KEY (`ZoneUnitId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci
  COMMENT='区服/合服单元累计注册人数（历史累计，不随删除角色递减）';

CREATE TABLE IF NOT EXISTS `zone_register_reservation` (
  `AccountId`    BIGINT UNSIGNED  NOT NULL COMMENT '账号 id',
  `ZoneUnitId`   INT UNSIGNED     NOT NULL COMMENT '合服单元 id',
  `ZoneId`       INT UNSIGNED     NOT NULL COMMENT '本次建号请求解析出的有效区服 id',
  `State`        TINYINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '0=PENDING(已占幂等键未计数) / 1=RESERVED(已计数待确认) / 2=CONFIRMED(建档完成)',
  `Token`        VARCHAR(64)      NOT NULL COMMENT '本次预留尝试的令牌；释放/确认必须匹配',
  `ReservedAtMs` BIGINT           NOT NULL DEFAULT 0 COMMENT '本次预留占用时刻（毫秒）；用于接管超时未完成的预留',
  `UpdatedAtMs`  BIGINT           NOT NULL DEFAULT 0 COMMENT '最后一次状态变更时刻（毫秒）',
  PRIMARY KEY (`AccountId`, `ZoneUnitId`),
  KEY `Idx_State_ReservedAt` (`State`, `ReservedAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci
  COMMENT='建号幂等键与预留状态机（AccountId × 合服单元；一账号一单元只允许一个角色）';
