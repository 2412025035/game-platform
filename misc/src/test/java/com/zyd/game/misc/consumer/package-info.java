/**
 * 三类角色的<b>独立消费样例</b>（任务书 §8.2 的验收项）。
 *
 * <p><b>为什么在测试树里</b>：任务书明确「先提供三类角色的独立消费样例，不为通过测试伪造完整跨服
 * 或 GM 产品」。它们的价值是证明「同一个已发布版本，三种访问方式给出同一份答案」，
 * 而不是提供产品级实现（真实游戏服还要接刷新通道、真实 GM 还要接页面与权限）。
 *
 * <p><b>三者真正的差别只在「怎么拿到快照」</b>：
 * <ul>
 *   <li>{@code GameServerWarZoneView} —— 按当前时间取一次，之后只查本地那份，<b>绝不重算</b>；</li>
 *   <li>{@code CrossServerWarZoneView} —— 启动/开局时固定一个版本号，之后所有路由都带着它；</li>
 *   <li>{@code GmWarZoneConsole} —— 允许看当前/未来/历史，并比较两份划分的差异。</li>
 * </ul>
 * 三者的查询逻辑相同，所以任何「同一版本给出不同成员」的差异都只能来自取快照那一步 ——
 * 这正是要分开成三个测试样例来暴露的东西。
 *
 * <p><b>共同的硬约束</b>：只依赖 {@code com.zyd.game.misc.warzone} 的公开类型与
 * {@code WarZoneQuery} 契约，不 import 任何引擎/存储/协议类型。这条由
 * {@code MiscClasspathIsolationTest} 在 classpath 层面保底。
 *
 * <p><b>与真实角色的关系（2026-11-04 补）</b>：产品侧的同名角色已经落在
 * {@code com.zyd.game.rpc.warzone.consumer}（{@code WarZoneGameServerRole} /
 * {@code WarZoneCrossServerRole} / {@code WarZoneGmRole}），它们把「怎么拿到快照」换成了
 * gRPC 客户端 + 本地缓存 + 刷新节拍。本包保留的是<b>不含传输、不含缓存</b>的那一层：
 * 用它证明「三种访问方式对同一份已发布版本给出同一份答案」这件事与传输无关。
 * 两边<b>不共享代码是故意的</b> —— 一旦共享，这条证明就会退化成「同一份代码自己证明自己」。
 * 判断改哪边：改的是「领域口径」（同一版本怎么读）→ 两边都要看；改的是「怎么拿到 / 怎么刷新」→ 只改 {@code consumer}。
 */
package com.zyd.game.misc.consumer;