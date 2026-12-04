/**
 * <b>GM 邮件 outbox 的投递器</b>：把 {@code platform_gm.user_mail_outbox} 里的待投递邮件
 * 按 {@code userId → originZoneId → user_z<originZoneId>} 落到玩家分片的 {@code user_mail}。
 *
 * <h2>为什么是离线 CLI 而不是常驻进程</h2>
 * 投递器要同时连 GM 库（outbox）与全部玩家分片（user_mail）。放进游戏服，等于让游戏服
 * 持有 GM 证据库的连接；放进 GM 进程，等于让 GM 持有全部分片的凭据。
 * 所以它做成「运维显式发起的一次进程」：跑完退出，凭据只在这一次执行期间存在
 * （与 {@code misc.mail.retention.MailRetentionMain} 同一形态）。
 *
 * <h2>边界</h2>
 * <ul>
 *   <li>本包<b>只做投递与撤回同步</b>：发邮件的校验（类型、发放范围）在 GM 侧
 *       {@code com.zyd.game.gm.mail.GmMailService}，玩家侧的读与领取在
 *       {@code com.zyd.game.misc.mail.MailboxStore}；</li>
 *   <li>本包<b>不实现 outbox 的 SQL</b>：那是 {@code com.zyd.game.misc.mail.outbox} 的职责，
 *       这里只调用端口，好让投递算法能用替身仓储单测（不连库）。</li>
 * </ul>
 */
package com.zyd.game.gameserver.ops.mail;
