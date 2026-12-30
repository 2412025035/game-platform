package com.zyd.game.controlplane;

import java.nio.file.Path;

import javax.sql.DataSource;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.misc.warzone.lease.FilePlacementAuditLog;
import com.zyd.game.misc.warzone.lease.JdbcPlacementLeaseStore;
import com.zyd.game.misc.warzone.lease.PlacementAuditLog;
import com.zyd.game.misc.warzone.lease.PlacementControlService;

/**
 * 装配控制面 Bean：资源库连接、条件更新仓储、审计流水与校验服务。
 */
@Configuration
@EnableConfigurationProperties(ControlPlaneProperties.class)
public class ControlPlaneConfig {

    @Bean
    public DataSource controlPlaneDataSource(ControlPlaneProperties properties) {
        if (properties.dbUrl().isBlank()) {
            throw new IllegalStateException("controlplane.db-url 必填（资源库连接；只读写 game_unit_lease）");
        }
        if (!properties.dbDriver().isEmpty()) {
            try {
                Class.forName(properties.dbDriver());
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException("找不到 controlplane.db-driver：" + properties.dbDriver(), e);
            }
        }
        return new DriverManagerDataSource(properties.dbUrl(), properties.dbUser(), properties.dbPassword());
    }

    @Bean
    public PlacementAuditLog placementAuditLog(ControlPlaneProperties properties) {
        return new FilePlacementAuditLog(Path.of(properties.auditFile()));
    }

    @Bean
    public PlacementControlService placementControlService(DataSource controlPlaneDataSource,
                                                           PlacementAuditLog placementAuditLog,
                                                           ControlPlaneProperties properties) {
        return new PlacementControlService(new JdbcPlacementLeaseStore(controlPlaneDataSource,
                System::currentTimeMillis, placementAuditLog, "control-plane", properties.routeTtlMs()));
    }
}
