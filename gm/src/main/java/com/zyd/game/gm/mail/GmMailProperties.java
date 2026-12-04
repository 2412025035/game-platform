package com.zyd.game.gm.mail;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 邮件配置（{@code gm.mail}）。
 *
 * <p><b>为什么默认关闭</b>：与「加密能力默认关闭」同一条 —— 升级一次部署不该因为
 * 少配一个键就起不来。未开启时接口不注册，请求得到 404（而不是「悄悄当成已发送」）。
 *
 * <p><b>开启后缺 {@code jdbc.url} 直接拒绝启动</b>：开了写邮件的入口却没有库，
 * 等于让 GM 以为发出去了、玩家永远收不到。这类静默失败必须变成启动期失败。
 *
 * @param enabled      是否启用邮件接口；默认 {@code false}
 * @param jdbc         {@code platform_gm} 库连接（outbox 所在库；{@code enabled=true} 时必填）
 * @param nodeId       Id 生成器的节点号（0~1023）。<b>同一环境内每个进程必须不同</b>：
 *                     邮件 id 由应用侧生成，两个 GM 进程用同一个节点号会偶发撞号
 * @param mailboxLimit 每个玩家允许的<b>未领取</b>邮件上限；默认 500。
 *                     <b>由投递器执行</b>（只有它连得上玩家分片，能读到真实的未领取数）；
 *                     GM 侧只在超限时看到 outbox 的 {@code FAILED + LastError}
 */
@ConfigurationProperties("gm.mail")
public record GmMailProperties(boolean enabled, Jdbc jdbc, Integer nodeId, Integer mailboxLimit) {

    /**
     * 邮件库连接参数。
     *
     * @param url      JDBC URL（必填）
     * @param username 用户名
     * @param password 口令（由部署方通过环境变量注入，不进仓库）
     * @param driver   驱动类名；为空时按 URL 自动发现
     */
    public record Jdbc(String url, String username, String password, String driver) {
    }

    /** 未领取邮件的默认上限（设计文档 §7 的建议值 100 已按用户要求调大）。 */
    public static final int DEFAULT_MAILBOX_LIMIT = 500;

    public GmMailProperties {
        nodeId = nodeId == null ? 1 : nodeId;
        mailboxLimit = mailboxLimit == null || mailboxLimit <= 0 ? DEFAULT_MAILBOX_LIMIT : mailboxLimit;
    }
}
