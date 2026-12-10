package com.zyd.game.gm.configparam;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.zaxxer.hikari.HikariDataSource;
import com.zyd.game.gm.peer.GmPeerCalls;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.configparam.ConfigParamStore;
import com.zyd.game.misc.configparam.publish.ConfigParamBaseWriter;
import com.zyd.game.misc.configparam.publish.JdbcConfigParamBaseWriter;

/**
 * 运营参数一键发布的装配（{@code gm.params.publish.*}）。
 *
 * <p><b>两个开关必须同时打开</b>：发布要读 {@code config_param}（判断哪些行变了）、写
 * {@code config_param} 与 {@code config_param_publish}，这些都在
 * {@code gm.params.jdbc.url} 指的库里，连接池由 {@link GmConfigParamConfig} 建。
 * 所以本类的所有 bean 都以<b>两个键同时为 true</b> 为前提；
 * 只开发布不开参数时由 {@link GmParamPublishRequirements} 在启动期
 * <b>直接失败并指名缺哪个键</b> —— 静默 404 会让人以为路径写错。
 *
 * <p><b>为什么不复用覆盖写入器</b>：{@code ConfigParamOverrideWriter} 写的是
 * {@code config_override}（临时覆盖），而这里写 base。两条路共用一个接口会让
 * 「谁写 base、谁写覆盖」这条分工在类型上消失。
 *
 * <p><b>并发</b>：本类只在启动期执行一次。
 */
@Configuration
@EnableConfigurationProperties(GmParamPublishProperties.class)
@ConditionalOnProperty(name = {"gm.params.publish.enabled", "gm.params.enabled"}, havingValue = "true")
public class GmParamPublishConfig {

    /**
     * 写入侧：{@code config_param} + {@code config_param_publish}。
     *
     * <p>复用参数库的连接池（{@code gm-params}），不再建第二个池：
     * 两张表在同一个库，第二个池只会多一份连接数上限要调。
     *
     * @param gmConfigParamDataSource 参数库连接池（由 {@link GmConfigParamConfig} 建）
     * @return base 写入器
     */
    @Bean
    public ConfigParamBaseWriter gmConfigParamBaseWriter(HikariDataSource gmConfigParamDataSource) {
        return new JdbcConfigParamBaseWriter(new Jdbc(gmConfigParamDataSource));
    }

    /**
     * 管理端逻辑。
     *
     * @param params         参数管理配置（取环境名）
     * @param publish        发布配置（白名单、上限、对端、口令、超时）
     * @param writer         写入侧
     * @param store          读取侧（判断遮蔽）
     * @return service
     */
    @Bean
    public GmParamPublishService gmParamPublishService(
            GmConfigParamProperties params, GmParamPublishProperties publish,
            ConfigParamBaseWriter writer, ConfigParamStore store) {
        return new GmParamPublishService(params, publish, writer, store,
                GmPeerCalls.reloadCaller(publish.deadlineMs()));
    }
}
