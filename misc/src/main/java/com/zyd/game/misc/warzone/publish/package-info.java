/**
 * 战区<b>发布</b>：写入侧契约 + 周期调度，自动与人工共用同一个入口。
 *
 * <p><b>定位</b>：本包分两半 ——
 * <ul>
 *   <li><b>契约</b>（{@code WarZoneRepository} / {@code WarZonePublicationService} / {@code PublishResult}）：
 *       存储（MySQL / Redis / 文件）由各角色的组合根提供适配器，本模块不创建静态单例去偷偷连库，
 *       那会让「查一次战区」被迫拉起整套基础设施；</li>
 *   <li><b>纯计算</b>（{@code PublicationSchedule} / {@code PeriodicPublisher} / {@code TickReport} /
 *       {@code EffectiveWindows} / {@code WarZoneRuleSource}）：周期边界、提前量、要不要发、发的结果说明。
 *       这些是领域规则而不是存储细节，所以在这里、有实现、有用例 ——
 *       留在每个存储适配器里各写一遍，就必然出现「文件仓储按新版本覆盖旧版本、数据库仓储按谁先写谁生效」。</li>
 * </ul>
 *
 * <p><b>三条硬约束</b>：
 * <ul>
 *   <li><b>版本号由持久化侧分配</b>，不是 JVM 计数器。用计数器意味着重启后回到 1，
 *       而历史版本已经用过那些号 —— 结果是「两个不同的内容自称同一版本」；</li>
 *   <li><b>冲突靠存储侧版本比较</b>（乐观锁），不靠 JVM 锁。多个节点同时发布是正常场景
 *       （定时任务 + 人工指定），JVM 锁对跨进程无效；</li>
 *   <li><b>时间全部显式传</b>（{@code nowMs} / {@code basisMs} / {@code atMs}），
 *       本包不出现 {@code System.currentTimeMillis()}。否则用例只能靠 sleep 或等真实某一秒，
 *       而「提前一天准备」这类缺陷恰恰只在特定时刻复现。</li>
 * </ul>
 *
 * <p><b>并发</b>：契约要求 {@code publish} 是<b>幂等</b>的 —— 同一份内容（摘要相同）重复提交
 * 不应产生新版本；{@code PeriodicPublisher} 本身无状态，但它<b>不保证集群只发布一次</b>，
 * 唯一性由仓储的乐观锁保证（多节点同时 tick 时一个赢、其余记 {@code CONFLICT} 并下一轮重试）。
 */
package com.zyd.game.misc.warzone.publish;