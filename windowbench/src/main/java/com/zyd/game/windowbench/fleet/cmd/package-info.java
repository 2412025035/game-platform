/**
 * 玩家脚本的<b>命令树模型</b>：{@code Command} 接口 + 各命令实现 + XML 解析与注册表。
 *
 * <h2>定位</h2>
 * <p>
 * {@link com.zyd.game.windowbench.fleet.cmd.PlayerScriptXml} 把脚本 XML 解析成
 * {@link com.zyd.game.windowbench.fleet.cmd.Command} 树，{@link com.zyd.game.windowbench.fleet.cmd.CommandRegistry}
 * 按名字把标签映射到实现（{@code send} / {@code sleep} / {@code repeat} / {@code sequence} /
 * {@code when} / {@code publish} / {@code take} …），
 * {@link com.zyd.game.windowbench.fleet.cmd.CommandContext} 提供执行期上下文，
 * {@link com.zyd.game.windowbench.fleet.cmd.Rendezvous} 做多玩家之间的会合点。
 *
 * <h2>为什么是「树」而不是「步骤数组」</h2>
 * <p>
 * 真实业务里有重试、条件分支、跨玩家同步，写成扁平步骤表后只能靠下标跳转，
 * 读起来就是一堆 {@code goto}。树的代价是执行期需要上下文对象，收益是脚本能表达
 * 「等队友就绪后再写」这类协作。
 *
 * <h2>并发约定与边界</h2>
 * <p>
 * 命令树在<b>该玩家的虚拟线程上</b>执行：{@code sleep} 只让本玩家让出，
 * {@code Rendezvous} 是唯一的跨线程等待点（有超时，超时按失败计，不无限挂）。
 * 因此命令实现里不许做全局阻塞，也不许持有跨玩家共享的可变状态 —— 那种状态要放
 * {@code FleetMetrics} 或 {@code Rendezvous}。XML 解析统一走 {@code SecureXml}（禁 DOCTYPE）。
 */
package com.zyd.game.windowbench.fleet.cmd;
