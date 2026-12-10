/**
 * <b>用户标记（「小号」判定 + 每日登录计数）</b>：从 {@code user} 包拆出来的第一个叶子功能。
 *
 * <p><b>职责</b>：
 * <ul>
 *   <li>{@code UserMarkHandler}：判断「这个账号是不是小号」（{@code isAssistAccount}），
 *       以及要不要重算（{@code needUpdateUserMark}）。<b>当前恒 {@code false}</b> ——
 *       既有实现就是 {@code return false;}，配置链在本仓库零调用方；
 *       真实现要产品定三件事（配置来源 / 判定规则 / 哪些账号算小号），见该类的 javadoc。</li>
 *   <li>{@code UserMarkDao}：每日登录计数（计数器 {@code CounterProvider}，不是 DB 表）。</li>
 *   <li>{@code UserMarkEventHandler}：订阅任务点变化，累计「日积分 / 军团活跃积分」。</li>
 * </ul>
 *
 * <p><b>为什么能单独成包</b>：它对 {@code user} 包的依赖只有公开类型（{@code User}），
 * 反过来的依赖点也只有三处（{@code UserData} 读小号标记、{@code AbstractLoginRegistrar}
 * 记每日登录、{@code UserModuleLifecycle} 起停事件处理器）—— 不需要为了拆包把核心类公开。
 *
 * <p><b>边界</b>：本包<b>不持有用户状态</b>（状态在 {@code UserData} / {@code User}），只做「查询与计数」；
 * 判定规则是产品口径，不要在代码里加隐式规则（例如按等级猜小号）。
 *
 * <p><b>并发</b>：{@code UserMarkDao} 走计数器（线程安全）；两个 Handler 无状态。
 */
package com.zyd.game.gameserver.user.mark;
