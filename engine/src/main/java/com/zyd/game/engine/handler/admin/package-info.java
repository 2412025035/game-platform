/**
 * 管理命令处理器：{@link com.zyd.game.engine.handler.admin.AdminMessageHandler} 与
 * {@link com.zyd.game.engine.handler.admin.AdminResultCode}。
 *
 * <p>
 * <b>安全边界</b>：管理命令只在<b>来源 IP 在白名单 + 账号密码正确 + 超级管理员标志</b>
 * 三者都通过时才执行。每条拒绝路径都会记日志（{@code Illegal administrator(...)}）——
 * 失败必须可见，否则"为什么这条命令没生效"要靠猜。
 *
 * <p>
 * <b>依赖方向</b>：{@code handler.admin -> handler}（基类与工厂）、{@code -> message.admin}、
 * {@code -> session}、{@code -> event}、{@code -> log}、{@code -> 门面包}。
 *
 * <p>
 * <b>边界</b>：本包可以调用 {@code MessageHandlerFactory.reload()} 做运行时重载 ——
 * 该方法的可见性是为这条调用放宽的（见 {@code handler} 的包注释）。
 * 重载的应答码<b>必须</b>取自返回的 {@code ResourceReloadReport}（{@code reload_proto} 已如此）：
 * 恒回 {@code SUCCESS} 会让"资源全坏"看起来与"全部装上"一样。
 */
package com.zyd.game.engine.handler.admin;
