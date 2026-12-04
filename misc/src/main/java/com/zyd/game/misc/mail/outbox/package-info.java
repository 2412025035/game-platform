/**
 * <b>GM 邮件 outbox</b>：GM 只写全局库（{@code platform_gm.user_mail_outbox}），
 * 由投递器按 {@code userId → user_z<originZoneId>} 写入玩家分片库的 {@code user_mail}。
 *
 * <h2>为什么放在 {@code misc}</h2>
 * 这里只有「表结构 + 状态迁移」两件事，不依赖 Spring、不依赖 GM 的认证模型；
 * GM 进程与离线投递器（{@code ops-toolkit} 的 {@code MailOutboxDeliverMain}）都要用它。
 * 放在 {@code gm} 会让投递器为了一个 JDBC 仓储把整个 Spring Boot 模块拉进 classpath。
 *
 * <h2>边界</h2>
 * <ul>
 *   <li>本包<b>不路由</b>：{@code userId → 哪个库} 由投递器决定（它才持有资源库与分片连接）；</li>
 *   <li>本包<b>不投递</b>：只提供 outbox 的读写与状态迁移，避免「库访问」与「跨库投递」混在一处；</li>
 *   <li>玩家侧（已读 / 领取）不在这里：那些动作发生在分片的 {@code user_mail}，见
 *       {@code com.zyd.game.misc.mail.MailboxStore}。</li>
 * </ul>
 */
package com.zyd.game.misc.mail.outbox;
