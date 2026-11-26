-- GM 的审计表（platform 自有库）。
--
-- 设计要点：
--   1) 一条请求一行（含被拒绝的请求）：401/403 才是最该看的 —— 连续 401 是口令爆破，
--      连续 403 是有人在试探自己也进不去的接口。只记成功请求等于把这两类信号丢掉；
--   2) 时间用 BIGINT 毫秒而不是 DATETIME：与 user_item 的 UpdatedAtMs 同一口径，
--      不受服务器时区与 session time_zone 影响；需要人类可读时在查询里换算；
--   3) Path 不含查询串：查询串可能带 token 或用户输入，写进审计等于把敏感值复制一份；
--   4) 没有外键、没有触发器：操作员目前来自配置（内存表），不是本库的行；
--      将来迁到库表时再评估是否加约束；
--   5) 只增不改：这张表是证据，不提供 UPDATE/DELETE 的应用入口。
--
-- 读写方：gm 模块的 com.zyd.game.gm.audit.JdbcAuditStore（只写 + 将来的只读查询）。
-- 保留期与归档由部署方决定（示例：按 Idx_Time 定期导出后删除历史分区），本脚本不做数据清理。

USE `platform_gm`;

CREATE TABLE IF NOT EXISTS `gm_audit_log` (
  `Id`           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '自增主键，供分页与按时间回溯',
  `OccurredAtMs` BIGINT       NOT NULL COMMENT '请求结束时刻的毫秒时间戳（UTC 口径）',
  `Operator`     VARCHAR(64)  NOT NULL COMMENT '操作员登录名；未认证请求固定写 -',
  `Method`       VARCHAR(8)   NOT NULL COMMENT 'HTTP 方法',
  `Path`         VARCHAR(255) NOT NULL COMMENT '请求路径，不含查询串',
  `Status`       INT          NOT NULL COMMENT 'HTTP 状态码',
  `Outcome`      VARCHAR(16)  NOT NULL COMMENT 'OK / UNAUTHENTICATED / FORBIDDEN / CLIENT_ERROR / SERVER_ERROR / UNKNOWN',
  `DurationMs`   INT          NOT NULL COMMENT '处理耗时（毫秒），含被拒绝的请求',
  `ClientIp`     VARCHAR(64)  NOT NULL COMMENT '对端地址；反向代理后是代理地址（见 gm/README 的已知边界）',
  `UserAgent`    VARCHAR(255) NULL COMMENT 'UA 摘要，超长截断',
  `Detail`       VARCHAR(512) NULL COMMENT '失败摘要（异常类名/原因），不含凭据与请求体',
  PRIMARY KEY (`Id`),
  KEY `Idx_Operator_Time` (`Operator`, `OccurredAtMs`),
  KEY `Idx_Time` (`OccurredAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='GM 操作审计：每条请求一行，只增不改';
