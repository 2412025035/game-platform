/**
 * <b>引擎级组合根</b>：自有引擎上「整个进程要装什么」的地方。
 *
 * <p><b>为什么单独一个包</b>（2026-11-09）：这个扩展原先叫 {@code EngineUserExtension} 且放在
 * {@code user} 包里，但它后来还要起战区模块（{@code warzone}）与跨服网关（{@code crossserver}）——
 * 那是<b>引擎级</b>的装配，不是 user 模块的一部分。放在 user 包下会让「进程装配」藏在某个业务模块里，
 * 读代码的人会以为它只服务登录。
 *
 * <p><b>分工</b>：
 * <ul>
 *   <li>本包：引擎扩展（生命周期、启动顺序、失败取舍）；</li>
 *   <li>{@code user}：{@code UserRuntime}（装端口 / 初始化模块）与 {@code UserCommandListeners}
 *       （四条用户命令）。包内实现仍然包内可见；</li>
 *   <li>{@code warzone} / {@code crossserver}：各自的组合根，本包只负责「何时 start / close」。</li>
 * </ul>
 *
 * <p><b>启动顺序</b>：user 端口与模块 → 用户命令监听器 → 战区模块 → 跨服网关。
 * 关闭严格逆序（先停跨服、再停战区、最后拆 user 模块）：反过来的话，
 * 刷新线程/网关可能在依赖已经拆掉之后还跑一轮。
 */
package com.zyd.game.gameserver.runtime;
