package com.zyd.game.gm.mail;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.zaxxer.hikari.HikariDataSource;
import com.zyd.game.gm.user.GmItemProperties;
import com.zyd.game.gm.user.GmItemScopePolicy;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.pool.HikariPools;
import com.zyd.game.misc.id.LocalIdGenerator;
import com.zyd.game.misc.mail.outbox.JdbcGmMailOutboxStore;
import com.zyd.game.misc.mail.outbox.MailOutboxStore;

/**
 * 邮件的装配：<b>只在 {@code gm.mail.enabled=true} 时才创建</b>。
 *
 * <p><b>为什么默认不装配</b>：与「加密能力默认关闭」同一条 —— 少配一个键不该让进程起不来。
 * 未开启时接口也不注册，请求得到 404（明确说「没有这个功能」），
 * 而不是「接口在、只是静默不写库」。
 *
 * <p><b>开启后缺 {@code gm.mail.jdbc.url} 直接失败</b>：见 {@link #gmMailDataSource}。
 *
 * <p><b>为什么连的是 {@code platform_gm} 而不是玩家库</b>（2026-12-03 修订）：
 * 邮件是玩家资产，权威行在 {@code user_z<originZoneId>.user_mail}；GM 不持有玩家分片的
 * 连接与凭据。GM 只写自己库里的 {@code user_mail_outbox}，投递器
 * （{@code MailOutboxDeliverMain}）按 userId 路由到目标分片。
 */
@Configuration
@EnableConfigurationProperties(GmMailProperties.class)
@ConditionalOnProperty(name = "gm.mail.enabled", havingValue = "true")
public class GmMailConfig {

    /**
     * outbox 所在库的连接池（{@code platform_gm}）。
     *
     * @throws IllegalStateException 开了邮件功能却没有 {@code gm.mail.jdbc.url}
     */
    @Bean(destroyMethod = "close")
    public HikariDataSource gmMailDataSource(GmMailProperties properties) {
        GmMailProperties.Jdbc jdbc = properties.jdbc();
        if (jdbc == null || jdbc.url() == null || jdbc.url().isBlank()) {
            throw new IllegalStateException(
                    "已开启 GM 邮件（gm.mail.enabled=true），但没有配置 gm.mail.jdbc.url。"
                            + "没有库就没法写邮件，而「GM 显示已发送、玩家收不到」是最难查的一类问题："
                            + "要么配好 platform_gm 库（见 db/schema/13-platform_gm.schema.sql 的 user_mail_outbox），"
                            + "要么显式设置 gm.mail.enabled=false");
        }
        return HikariPools.create(jdbc.url(), jdbc.username(), jdbc.password(), jdbc.driver(),
                null, "gm-mail");
    }

    @Bean
    public MailOutboxStore mailboxOutboxStore(HikariDataSource gmMailDataSource) {
        return new JdbcGmMailOutboxStore(new Jdbc(gmMailDataSource));
    }

    @Bean
    public GmMailService gmMailService(MailOutboxStore mailboxOutboxStore, GmMailProperties properties,
                                       GmItemScopePolicy scopePolicy) {
        // id 在应用侧生成：自增主键会强迫「插入后立刻回读 id」，那条写入就没法进入批量刷库。
        // 节点号来自配置，同一环境内每个 GM 进程必须不同（否则偶发撞号）。
        // 邮箱上限不在这里判：只有投递器连得上玩家分片，能读到真实的未领取数。
        return new GmMailService(mailboxOutboxStore, new LocalIdGenerator(properties.nodeId()), scopePolicy);
    }
}
