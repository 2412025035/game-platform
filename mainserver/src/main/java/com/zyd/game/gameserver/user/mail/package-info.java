/**
 * <b>游戏服侧的邮箱</b>：玩家读邮件、标已读、领取邮件附件。
 *
 * <p><b>定位</b>：服务端能力层。写邮件的是 GM 进程（写 {@code platform_gm.user_mail_outbox}，
 * 由投递器落到玩家分片 {@code user_z<originZoneId>.user_mail}），
 * 本包只负责「玩家这一侧的三个动作」，模型与状态判据来自 {@code com.zyd.game.misc.mail}。
 *
 * <p><b>依赖方向</b>：本包依赖 {@code misc.mail}（共享模型与仓储端口）与
 * {@code user.item}（发放口）。<b>不要</b>让 {@code user.item} 反过来依赖本包 ——
 * 物品余额是底层资产，邮件只是它的一个来源，反过来会让「物品」认识「邮件」。
 *
 * <p><b>并发约定</b>：{@link com.zyd.game.gameserver.user.mail.MailboxService#claim}
 * <b>必须在用户串行上下文</b>里调用（在线投用户 Actor、离线走写闸门）。实测（2026-11-30）：
 * 绕过串行上下文并发用同一个 {@code mail:<userId>:<mailId>} 命令身份调发放，命令记录会抛
 * 「命令记录被写入了两次」—— 那是刻意的并发暴露，不是可以忽略的噪音。
 *
 * <p><b>不做什么</b>：不写 {@code user_item}（那是 {@code user.item} 的事）、
 * 不定义协议（协议在 {@code game-platform/proto}）、不做过期清理（部署方按索引做）。
 */
package com.zyd.game.gameserver.user.mail;
