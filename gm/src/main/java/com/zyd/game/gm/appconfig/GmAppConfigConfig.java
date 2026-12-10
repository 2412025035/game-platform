package com.zyd.game.gm.appconfig;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.zaxxer.hikari.HikariDataSource;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.pool.HikariPools;
import com.zyd.game.misc.appconfig.AppConfigStore;
import com.zyd.game.misc.appconfig.AppConfigWriter;
import com.zyd.game.misc.appconfig.JdbcAppConfigStore;
import com.zyd.game.misc.appconfig.JdbcAppConfigWriter;

/**
 * 通用配置管理端的装配（{@code gm.app-config.*}）。
 *
 * <p><b>默认关闭</b>：{@code gm.app-config.enabled} 默认 {@code false} 时没有连接池、
 * 没有 service、控制器也不注册 —— 访问接口得到 404（表示「这个部署没开」，不是路径写错）。
 *
 * <p><b>启用时缺键就拒绝启动</b>：{@code gm.app-config.jdbc.url} 与 {@code gm.app-config.env}
 * 是硬依赖。半可用（接口在、但不知道该读哪个环境）比不可用更糟：它会读到一个空环境，
 * 页面显示「一条配置都没有」，而人第一反应是「配置没生效」。
 *
 * <p><b>为什么单独一个连接池</b>：这两张表在 {@code platform_config} 库，
 * 与审计（{@code platform_gm}）不是同一个库。分开两个池，库名留在配置里而不是写死在代码里。
 *
 * <p><b>并发</b>：本类只在启动期执行一次。
 */
@Configuration
@EnableConfigurationProperties(GmAppConfigProperties.class)
@ConditionalOnProperty(name = "gm.app-config.enabled", havingValue = "true")
public class GmAppConfigConfig {

    /**
     * {@code platform_config} 库的连接池。
     *
     * <p>池名固定 {@code gm-app-config}：一个 GM 进程只有一个通用配置库连接池，
     * 固定名字让 Hikari 的日志与线程名能直接对应到「哪个池」。
     *
     * @param properties 配置
     * @return 连接池；URL 或环境缺失时当场失败，消息指名缺哪个键
     */
    @Bean(destroyMethod = "close")
    public HikariDataSource gmAppConfigDataSource(GmAppConfigProperties properties) {
        GmAppConfigProperties.Jdbc jdbc = properties.jdbc();
        if (jdbc == null || jdbc.url() == null || jdbc.url().isBlank()) {
            throw new IllegalStateException(
                    "已启用通用配置管理（gm.app-config.enabled=true），但没有配置 gm.app-config.jdbc.url。"
                            + "这两张表在 platform_config 库（见 db/schema/11-platform_config.schema.sql）");
        }
        if (properties.env() == null || properties.env().isBlank()) {
            throw new IllegalStateException(
                    "已启用通用配置管理，但没有配置 gm.app-config.env（dev / test / prod）。"
                            + "不配环境只能靠猜，而猜错的表现是「页面里一条配置都没有」");
        }
        return HikariPools.create(jdbc.url(), jdbc.username(), jdbc.password(), jdbc.driver(),
                null, "gm-app-config");
    }

    /**
     * 读取侧（一条 SELECT，没有合并）。
     *
     * @param gmAppConfigDataSource 平台库连接池
     * @param properties            配置（取环境名）
     * @return 只读入口
     */
    @Bean
    public AppConfigStore gmAppConfigStore(HikariDataSource gmAppConfigDataSource,
                                           GmAppConfigProperties properties) {
        return new JdbcAppConfigStore(new Jdbc(gmAppConfigDataSource), properties.env());
    }

    /**
     * 写入侧（值 + 版本 + 记录同一事务）。
     *
     * @param gmAppConfigDataSource 平台库连接池
     * @return 写入器
     */
    @Bean
    public AppConfigWriter gmAppConfigWriter(HikariDataSource gmAppConfigDataSource) {
        return new JdbcAppConfigWriter(new Jdbc(gmAppConfigDataSource));
    }

    /**
     * 管理端逻辑。
     *
     * @param store      读取侧
     * @param writer     写入侧
     * @param properties 配置（白名单、环境）
     * @return service
     */
    @Bean
    public GmAppConfigService gmAppConfigService(AppConfigStore store, AppConfigWriter writer,
                                                 GmAppConfigProperties properties) {
        return new GmAppConfigService(store, writer, properties);
    }
}
