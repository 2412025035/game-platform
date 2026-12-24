package com.zyd.game.gm.audit;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.zaxxer.hikari.HikariDataSource;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.pool.HikariPools;

/**
 * 审计的装配：连接池、存储、过滤器。
 *
 * <p><b>配置缺失就拒绝启动</b>：{@code gm.audit.enabled} 为 true（默认）时，
 * {@code gm.audit.jdbc.url} 必须有值，否则 {@link #gmAuditDataSource} 抛异常。
 * 理由见 {@code audit/package-info.java}：开了审计却没库，等于「以为在记、其实没记」。
 *
 * <p><b>为什么过滤器要额外声明一个禁用的注册</b>：{@code AuditFilter} 是一个
 * {@code Filter} 类型的 bean，Spring Boot 会把它**自动注册到 Servlet 容器**，
 * 于是同一次请求会经过它两次（一次在 Security 链之外、一次在链内），
 * 审计表就会出现成对重复的行。这里显式关掉容器注册，只保留 Security 链内的那一次。
 *
 * <p><b>连接池生命周期</b>：由 {@link #gmAuditDataSource} 创建、由 Boot 调 {@code close()} 关闭；
 * {@link Jdbc} 只是它的薄封装，自身没有需要关闭的资源。
 */
@Configuration
@EnableConfigurationProperties(GmAuditProperties.class)
public class GmAuditConfig {

    /**
     * 管理库连接池。
     *
     * <p>池名固定 {@code gm-audit}：一个 GM 进程只有一个审计库连接池，
     * 固定名字让 Hikari 的日志与线程名可以直接对应到「哪个池」。
     *
     * @param properties 审计配置
     * @return 连接池；URL 缺失时当场失败，消息指名缺哪个键
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "gm.audit.enabled", havingValue = "true", matchIfMissing = true)
    public HikariDataSource gmAuditDataSource(GmAuditProperties properties) {
        GmAuditProperties.Jdbc jdbc = properties.jdbc();
        if (jdbc == null || jdbc.url() == null || jdbc.url().isBlank()) {
            throw new IllegalStateException(
                    "已开启 GM 审计（gm.audit.enabled=true，默认值），但没有配置 gm.audit.jdbc.url。"
                            + "审计表是操作记录的唯一下落，不允许「以为在记、其实没记」："
                            + "要么配好 GM 自己的管理库（platform_gm，见 db/schema/13-platform_gm.schema.sql），"
                            + "要么显式设置 gm.audit.enabled=false（会放弃追责能力，仅限本地开发）");
        }
        return HikariPools.create(jdbc.url(), jdbc.username(), jdbc.password(), jdbc.driver(),
                null, "gm-audit");
    }

    @Bean
    @ConditionalOnProperty(name = "gm.audit.enabled", havingValue = "true", matchIfMissing = true)
    public JdbcAuditStore auditStore(
            @Qualifier("gmAuditDataSource") HikariDataSource gmAuditDataSource) {
        // 返回具体类型而不是 AuditStore：调用方分别按 AuditStore（过滤链，只写）与
        // AuditQueryStore（查询接口，只读）注入同一个实例。若这里只声明 AuditStore，
        // 查询接口就注入不到这个 bean。
        return new JdbcAuditStore(new Jdbc(gmAuditDataSource));
    }

    @Bean
    @ConditionalOnProperty(name = "gm.audit.enabled", havingValue = "true", matchIfMissing = true)
    public AuditFilter auditFilter(JdbcAuditStore auditStore, GmAuditProperties properties) {
        // 传具体类型（它同时实现 AuditStore 与 AuditQueryStore，会让按接口注入出现歧义）。
        return new AuditFilter(auditStore, properties.skipPaths());
    }

    /**
     * 阻止容器再注册一次 {@link AuditFilter}（见类注释）。
     *
     * @param filter 审计过滤器
     * @return 已禁用的注册项
     */
    @Bean
    @ConditionalOnProperty(name = "gm.audit.enabled", havingValue = "true", matchIfMissing = true)
    public FilterRegistrationBean<AuditFilter> auditFilterContainerRegistration(AuditFilter filter) {
        FilterRegistrationBean<AuditFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }
}
