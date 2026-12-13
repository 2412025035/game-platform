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
 * <p><b>为什么这里没有「邮箱上限」</b>（2026-12-04 移除）：上限是**懒删除**
 * （投递成功后删最早的「附件已领取 / 无附件」邮件），由投递器在目标分片上执行 ——
 * 只有它连得上玩家分片。GM 侧读不到真实邮件数，所以不留一个「配了也不生效」的键：
 * 上限只由 {@code MailOutboxDeliverMain --mailbox-limit} 控制（默认 500）。
 *
 * @param enabled 是否启用邮件接口；默认 {@code false}
 * @param jdbc    {@code platform_gm} 库连接（outbox 所在库；{@code enabled=true} 时必填）
 * @param nodeId  Id 生成器的节点号（0~1023）。<b>同一环境内每个进程必须不同</b>：
 *                受理行 id 由应用侧生成，两个 GM 进程用同一个节点号会偶发撞号
 * @param resourceJdbc 区服目录所在资源库；广播 ZONE/UNIT 解析使用。未配时复用 {@link #jdbc}
 *                     仅适用于本地同实例/同库名账号可访问 resource 的部署，生产应显式配置
 */
@ConfigurationProperties("gm.mail")
public record GmMailProperties(boolean enabled, Jdbc jdbc, Integer nodeId, Jdbc resourceJdbc) {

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

    public GmMailProperties {
        nodeId = nodeId == null ? 1 : nodeId;
    }
}
