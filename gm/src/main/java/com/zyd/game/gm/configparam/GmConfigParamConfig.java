package com.zyd.game.gm.configparam;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.zaxxer.hikari.HikariDataSource;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.pool.HikariPools;
import com.zyd.game.misc.configparam.ConfigParamStore;
import com.zyd.game.misc.configparam.JdbcConfigParamStore;
import com.zyd.game.misc.configparam.publish.ConfigParamOverrideWriter;
import com.zyd.game.misc.configparam.publish.JdbcConfigParamOverrideWriter;

/**
 * 运营参数管理端的装配（{@code gm.params.*}）。
 *
 * <p><b>默认不装配</b>：{@code gm.params.enabled} 默认 {@code false}，此时没有连接池、
 * 没有 service、控制器也不注册 —— 访问接口得到 404。这与审计的方向相反（审计默认开、
 * 缺库拒绝启动），因为后果不同：审计关掉是「没留痕」，参数管理关掉只是「少一个页面」。
 *
 * <p><b>启用时缺键就拒绝启动</b>：{@code gm.params.jdbc.url} 与 {@code gm.params.env} 是硬依赖。
 * 半可用（接口在、但不知道该读哪个环境）比不可用更糟：它会读到一个空环境，
 * 页面显示「一个参数都没有」，而人第一反应是「导出没生效」。
 *
 * <p><b>为什么单独一个连接池</b>：这两张表在 {@code platform_config} 库，
 * 而审计与发放命令在 {@code platform_gm} 库。同一个池跨库要写死库名，
 * 换环境就得改代码；分开两个池，库名留在配置里。
 *
 * <p><b>并发</b>：本类只在启动期执行一次。
 */
@Configuration
@EnableConfigurationProperties(GmConfigParamProperties.class)
@ConditionalOnProperty(name = "gm.params.enabled", havingValue = "true")
public class GmConfigParamConfig {

    /**
     * {@code platform_config} 库的连接池。
     *
     * <p>池名固定 {@code gm-params}：一个 GM 进程只有一个参数库连接池，
     * 固定名字让 Hikari 的日志与线程名能直接对应到「哪个池」。
     *
     * @param properties 参数管理配置
     * @return 连接池；URL 或环境缺失时当场失败，消息指名缺哪个键
     */
    @Bean(destroyMethod = "close")
    public HikariDataSource gmConfigParamDataSource(GmConfigParamProperties properties) {
        GmConfigParamProperties.Jdbc jdbc = properties.jdbc();
        if (jdbc == null || jdbc.url() == null || jdbc.url().isBlank()) {
            throw new IllegalStateException(
                    "已启用运营参数管理（gm.params.enabled=true），但没有配置 gm.params.jdbc.url。"
                            + "这两张表在 platform_config 库（见 db/schema/11-platform_config.schema.sql）");
        }
        if (properties.env() == null || properties.env().isBlank()) {
            throw new IllegalStateException(
                    "已启用运营参数管理，但没有配置 gm.params.env（dev / test / prod）。"
                            + "不配环境只能靠猜，而猜错的表现是「读到一个空环境、页面显示没有参数」");
        }
        return HikariPools.create(jdbc.url(), jdbc.username(), jdbc.password(), jdbc.driver(),
                null, "gm-params");
    }

    /**
     * 读取侧（base 与覆盖合并）。
     *
     * @param gmConfigParamDataSource 参数库连接池
     * @param properties             配置（取环境名）
     * @return 只读的参数入口
     */
    @Bean
    public ConfigParamStore gmConfigParamStore(
            HikariDataSource gmConfigParamDataSource, GmConfigParamProperties properties) {
        return new JdbcConfigParamStore(new Jdbc(gmConfigParamDataSource), properties.env());
    }

    /**
     * 写入侧（只写 {@code config_override}）。
     *
     * @param gmConfigParamDataSource 参数库连接池
     * @return 覆盖写入器
     */
    @Bean
    public ConfigParamOverrideWriter gmConfigParamWriter(HikariDataSource gmConfigParamDataSource) {
        return new JdbcConfigParamOverrideWriter(new Jdbc(gmConfigParamDataSource));
    }

    /**
     * 管理端逻辑。
     *
     * @param store      读取侧
     * @param writer     写入侧
     * @param properties 配置（白名单、到期上限）
     * @return service
     */
    @Bean
    public GmConfigParamService gmConfigParamService(
            ConfigParamStore store, ConfigParamOverrideWriter writer, GmConfigParamProperties properties) {
        return new GmConfigParamService(store, writer, properties);
    }
}
