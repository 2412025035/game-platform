/**
 * <b>GM 侧邮件</b>：发信、撤回、查询。玩家侧的读取与领取在游戏服
 * （{@code com.zyd.game.gameserver.user.mail}）。
 *
 * <p><b>为什么 GM 只写不收</b>：邮件是「待领清单」，不是库存。GM 发信只插一行
 * {@code platform_gm.user_mail_outbox}（单语句、天然原子），由投递器
 * （{@code ops-toolkit} 的 {@code MailOutboxDeliverMain}）按 {@code userId} 落到玩家分片
 * {@code user_z<originZoneId>.user_mail}；玩家领取时才由游戏服加物品。
 * 这样 GM 侧要回答的问题从「发到了没有」变成「邮件写进去没有」。
 *
 * <p><b>跨进程契约</b>：两边共用 {@code com.zyd.game.misc.mail} 的模型与状态判据
 * （未过期 / 未领取 / 未撤回）。<b>不要</b>在任一进程里再写一份判据 ——
 * 两份判据漂移的表现是「界面显示能领、点下去报错」。
 *
 * <p><b>默认关闭</b>：{@code gm.mail.enabled=false} 时本包的 bean 与控制器都不注册
 * （请求 404）；开启后缺 {@code gm.mail.jdbc.url} 直接拒绝启动。
 *
 * <p><b>id 由应用侧生成</b>（{@code misc.id.LocalIdGenerator}）：自增主键会强迫
 * 「插入后立刻回读 id」，那条写入就进不了定时批量刷库。
 */
package com.zyd.game.gm.mail;
