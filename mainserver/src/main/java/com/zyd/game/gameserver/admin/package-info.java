/**
 * 后台管理命令：{@code AdminExtension} 分发 + {@code AdminHandler} 执行 + 一批 {@code AdminHandler_*} 子命令。
 *
 * <p><b>定位</b>：GM/运维用的命令入口（踢人、查在线、调 worker 数、初始化机器人……）。
 * 命名约定：一个子命令一个类，前缀 {@code AdminHandler_}，后缀即命令语义
 * （{@code AdminHandler_KickOutUser}、{@code AdminHandler_PrintAdminCmds}、{@code AdminHandler_PrintUser}）。
 *
 * <p><b>2026-11-18 移除三条命令</b>：{@code reload} / {@code print_reload}（热更框架 v1，待重新设计）与
 * {@code destruct_control}（自毁倒计时，全仓零回调注册 = 触发后什么也不做）。删命令与删实现是两件事：
 * {@code ClientEntryPointsTest} 先红、再删实现，就是为了让「命令表与实现不一致」不会静默通过。
 * 热更现在只剩两条自有路径（配置缓存 30 秒、区服 60 秒），见 {@code archive/plans/done/dependency-exit.md} 第 6 节。
 *
 * <p><b>依赖方向</b>（实测）：依赖 {@code compat / log / user / warzone}。不依赖 {@code dev}（探针不在这里）。
 *
 * <p><b>必须知道的边界</b>：
 * <ul>
 *   <li><b>权限不在本包</b>：谁能连上来由部署侧的入口与网络策略决定，包内不做鉴权。
 *       所以新增命令时假定「调用方有全权限」，危险操作要二次确认（参数里要求明确的目标 userId 等）；</li>
 *   <li><b>命令是「同步执行在请求线程上」</b>：耗时操作（遍历在线用户、{@code shell} 命令）会占住那条链路，
 *       要分批或投递到调度线程；</li>
 *   <li>命令的输出走日志框架（异步 appender），不是 stdout —— 与「报告出口」区分开。</li>
 * </ul>
 */
package com.zyd.game.gameserver.admin;
