-- =====================================================================
-- 16-platform-zone-node.sql —— 归属从 host:port 改为 nodeId
--
-- 背景：旧口径是「本机 Host:Port 与 ZoneConfig.HostPort4MainServer 逐字比较」，
-- 于是换机器/改端口 = 全区服都不属于本机（登录回 101，日志干净），
-- 同一个合服单元还能被两行配到不同进程（单元级数据各写一份）。
-- 现在归属由 ZoneResource.NodeId 决定：一个单元一行、一行一个 nodeId，
-- 「同单元拆进程」在 schema 层就不可能。
--
-- 本文件作用于**资源库**（`resource`），由 dev/LocalResourceDbInitializer 在
-- `92-local-resource-overlay.sql` 之后执行（覆盖层先跑，所以这里能拿到已灌好的单元行）。
--
-- 为什么旧的 `ZoneConfig.HostPort4MainServer` / `HostPort4MainApp` **不在本文件删**：
-- 这两列是 NOT NULL、没有默认值，而 `92-local-resource-overlay.sql`（覆盖层）总是**第一个**执行、
-- 并且要给它们插值 —— 若在本文件删列，重跑建库时覆盖层的 INSERT 会因为「列不存在」失败。
-- 所以删列写在覆盖层自己里（先删列、再插数据，顺序永远自洽）。代码侧已完全不读这两列。
--
-- 幂等：CREATE TABLE IF NOT EXISTS + information_schema 判断后的 PREPARE/EXECUTE
-- （MySQL 没有 ADD COLUMN IF NOT EXISTS）。不依赖 SUPER / CREATE ROUTINE 权限。
-- =====================================================================

-- ---------------------------------------------------------------------
-- 1) 节点目录：nodeId → 对外地址
--    TcpHostPort  客户端连的端口
--    PeerHostPort 进程间互调（GM / 跨服）的端口
--    两者必须分开：混用会把客户端流量引到互调端点（协议不同，握手失败）。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `nodeconfig` (
  `NodeId`       INT          NOT NULL,
  `TcpHostPort`  VARCHAR(64)  NOT NULL,
  `PeerHostPort` VARCHAR(64)  NOT NULL,
  `Description`  VARCHAR(200) NULL DEFAULT NULL,
  PRIMARY KEY (`NodeId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- ---------------------------------------------------------------------
-- 2) ZoneResource.NodeId：单元归属的节点（0 = 还没回填，永不属于任何节点）
-- ---------------------------------------------------------------------
SET @has_node_id := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'zoneresource' AND COLUMN_NAME = 'NodeId');
SET @ddl := IF(@has_node_id = 0,
  'ALTER TABLE `zoneresource` ADD COLUMN `NodeId` INT NOT NULL DEFAULT 0 AFTER `ZoneResourceId`',
  'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ---------------------------------------------------------------------
-- 3) 本地开发用的节点与回填
--    本机只有一个节点（nodeId=1，地址与 msWorkspaceConfig.xml 的
--    Host/TCPSeverPort 一致时客户端才连得上）。
--    回填只改 NodeId=0 的行：重跑不会覆盖运维手工改过的归属。
-- ---------------------------------------------------------------------
INSERT INTO `nodeconfig` (`NodeId`, `TcpHostPort`, `PeerHostPort`, `Description`)
VALUES (1, '127.0.0.1:61234', '127.0.0.1:61235', '本地开发节点')
ON DUPLICATE KEY UPDATE
  `TcpHostPort` = VALUES(`TcpHostPort`),
  `PeerHostPort` = VALUES(`PeerHostPort`),
  `Description` = VALUES(`Description`);

UPDATE `zoneresource` SET `NodeId` = 1 WHERE `NodeId` = 0;
