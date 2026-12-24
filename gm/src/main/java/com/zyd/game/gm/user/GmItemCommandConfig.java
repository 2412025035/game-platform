package com.zyd.game.gm.user;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.zaxxer.hikari.HikariDataSource;
import com.zyd.game.jdbc.Jdbc;

/**
 * 物品发放命令（{@code gm_item_command}）与审批（{@code gm_approval_rule} /
 * {@code gm_item_approval}）的装配。
 *
 * <p><b>复用审计库的连接池</b>：三张表同在 {@code platform_gm}，一个 GM 进程不需要第二个池。
 * 池由 {@code GmAuditConfig} 创建并负责关闭（{@code destroyMethod = "close"}），
 * 这里只复用它包一层 {@link Jdbc}。
 *
 * <p><b>没有池时不拒绝启动</b>：{@code gm.audit.enabled=false}（仅限本地开发）时没有池，
 * 发放入口退化成「明确回 503」的占位实现。
 * 这与审计的 fail-closed 不矛盾 —— 审计缺库会让「所有操作都没留痕」，而这里缺库只是
 * 「发放入口不可用」；让查询、踢人一起起不来是过度反应。
 *
 * <p><b>并发</b>：本类只在启动期执行一次。
 */
@Configuration
@EnableConfigurationProperties(GmApprovalProperties.class)
public class GmItemCommandConfig {

    @Bean
    public GmApprovalRuleStore gmApprovalRuleStore(
            @Qualifier("gmAuditDataSource") ObjectProvider<HikariDataSource> auditDataSource) {
        HikariDataSource dataSource = auditDataSource.getIfAvailable();
        if (dataSource == null) {
            return new UnavailableGmApprovalRuleStore();
        }
        return new JdbcGmApprovalRuleStore(new Jdbc(dataSource));
    }

    @Bean
    public GmItemApprovalStore gmItemApprovalStore(
            @Qualifier("gmAuditDataSource") ObjectProvider<HikariDataSource> auditDataSource) {
        HikariDataSource dataSource = auditDataSource.getIfAvailable();
        if (dataSource == null) {
            return new UnavailableGmItemApprovalStore();
        }
        return new JdbcGmItemApprovalStore(new Jdbc(dataSource));
    }

    @Bean
    public GmItemCommandStore gmItemCommandStore(
            @Qualifier("gmAuditDataSource") ObjectProvider<HikariDataSource> auditDataSource) {
        HikariDataSource dataSource = auditDataSource.getIfAvailable();
        if (dataSource == null) {
            return new UnavailableGmItemCommandStore();
        }
        return new JdbcGmItemCommandStore(new Jdbc(dataSource));
    }

    @Bean
    public GmItemCommandMetrics gmItemCommandMetrics(GmItemCommandStore store,
                                                     ObjectProvider<io.micrometer.core.instrument.MeterRegistry> registries) {
        // 没有 MeterRegistry（极简配置/测试）时不注册指标，不影响发放入口。
        return new GmItemCommandMetrics(store, registries.getIfAvailable(), System::currentTimeMillis);
    }

    @Bean
    public GmItemGrantService gmItemGrantService(GmItemCommandStore store, UserItemGrantClient client,
                                                 GmApprovalRuleStore ruleStore,
                                                 GmItemApprovalStore approvalStore,
                                                 GmApprovalProperties approvalProperties,
                                                 ObjectProvider<UserItemPreviewClient> previewClient) {
        return new GmItemGrantService(store, client, ruleStore, approvalStore,
                approvalProperties.requireByDefault(), previewClient.getIfAvailable());
    }

    @Bean
    public GmItemApprovalService gmItemApprovalService(GmItemCommandStore store,
                                                       GmItemApprovalStore approvalStore,
                                                       GmItemGrantService grantService,
                                                       GmItemScopePolicy scopePolicy,
                                                       org.springframework.beans.factory.ObjectProvider<UserItemPreviewClient> previewClient) {
        return new GmItemApprovalService(store, approvalStore, grantService, scopePolicy,
                previewClient.getIfAvailable());
    }

    /**
     * 发放范围校验（白名单）。
     *
     * <p>依赖 {@code GmOperatorTable} 而不是 {@code GmSecurityProperties}：校验发生在
     * {@code GmOperatorTable.from} 之后，种类名/defineId 的形态已经在启动期规范化过，
     * 这里不需要再判一次 —— 两份判断迟早会分叉。
     */
    @Bean
    public GmItemScopePolicy gmItemScopePolicy(com.zyd.game.gm.security.GmOperatorTable table) {
        return new GmItemScopePolicy(table);
    }
}
