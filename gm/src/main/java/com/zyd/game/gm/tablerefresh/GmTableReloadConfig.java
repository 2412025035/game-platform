package com.zyd.game.gm.tablerefresh;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.zaxxer.hikari.HikariDataSource;
import com.zyd.game.gm.configparam.GmConfigParamProperties;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.pool.HikariPools;

/**
 * 「读表刷库」的装配（{@code gm.table-reload.*}）。
 *
 * <h2>两个连接，各管一件事</h2>
 * <ul>
 * <li><b>目标库</b>（{@code gm.table-reload.jdbc.*}）：被刷的活动参数表在这里；</li>
 * <li><b>平台库</b>（复用 {@code gm.params.jdbc.*} 的连接池）：写 {@code table_reload_log}。</li>
 * </ul>
 * 分开的理由：被刷的表不归平台管（是业务库），而刷库记录是平台侧的追责信息，
 * 与运营参数发布记录同库更便于对账。
 *
 * <p><b>依赖 {@code gm.params.enabled}</b>：本功能要用参数库那个连接池写记录，
 * 所以两个开关必须同时开；只开刷库不开参数会在启动期失败并指名缺哪个键
 * （见 {@link GmTableReloadRequirements}），而不是静默 404。
 *
 * <p><b>并发</b>：本类只在启动期执行一次。
 */
@Configuration
@EnableConfigurationProperties(GmTableReloadProperties.class)
@ConditionalOnProperty(name = {"gm.table-reload.enabled", "gm.params.enabled"}, havingValue = "true")
public class GmTableReloadConfig {

    /**
     * 目标库连接池。
     *
     * @param properties 刷库配置
     * @return 连接池；URL 缺失时当场失败并指名缺哪个键
     */
    @Bean(destroyMethod = "close")
    public HikariDataSource gmTableReloadDataSource(GmTableReloadProperties properties) {
        GmTableReloadProperties.Jdbc jdbc = properties.jdbc();
        if (jdbc == null || jdbc.url() == null || jdbc.url().isBlank()) {
            throw new IllegalStateException(
                    "已启用读表刷库（gm.table-reload.enabled=true），但没有配置 gm.table-reload.jdbc.url"
                            + "（被刷的活动参数表所在的库）");
        }
        if (properties.tables().isEmpty()) {
            throw new IllegalStateException(
                    "已启用读表刷库，但 gm.table-reload.tables 是空的 —— 空白名单等于一个表都不许刷，"
                            + "配了也用不了；请列出允许被刷的物理表名");
        }
        return HikariPools.create(jdbc.url(), jdbc.username(), jdbc.password(), jdbc.driver(),
                null, "gm-table-reload");
    }

    /**
     * 刷库服务：目标库 + 平台库（写记录）。
     *
     * @param target           目标库连接池
     * @param paramsDataSource 平台库连接池（{@code gm-params}，由 {@code GmConfigParamConfig} 建）
     * @param properties       刷库配置
     * @param params           参数管理配置（取环境名）
     * @return service
     */
    @Bean
    public TableReloadService gmTableReloadService(
            HikariDataSource target,
            @Qualifier("gmConfigParamDataSource") HikariDataSource paramsDataSource,
            GmTableReloadProperties properties,
            GmConfigParamProperties params) {
        return new TableReloadService(new Jdbc(target), new Jdbc(paramsDataSource), properties, params.env());
    }
}
