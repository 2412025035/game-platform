package com.zyd.game.controlplane;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 控制面配置（{@code controlplane.*}）。
 *
 * @param dbUrl     资源库 JDBC URL（含 resource schema；例如 jdbc:mariadb://.../resource?...）
 * @param dbUser    资源库账号
 * @param dbPassword 资源库口令（只从环境变量/仓库外配置读）
 * @param dbDriver  JDBC 驱动类（可空，默认由 URL 决定）
 * @param auditFile 归属迁移审计 JSONL 文件路径
 */
@ConfigurationProperties(prefix = "controlplane")
public record ControlPlaneProperties(String dbUrl, String dbUser, String dbPassword, String dbDriver,
                                     String auditFile) {

    public ControlPlaneProperties {
        dbUrl = dbUrl == null ? "" : dbUrl.trim();
        dbUser = dbUser == null ? "" : dbUser.trim();
        dbPassword = dbPassword == null ? "" : dbPassword;
        dbDriver = dbDriver == null ? "" : dbDriver.trim();
        auditFile = auditFile == null || auditFile.isBlank() ? "placement-audit.jsonl" : auditFile.trim();
    }
}
