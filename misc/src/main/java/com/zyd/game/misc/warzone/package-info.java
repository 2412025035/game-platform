/**
 * 战区（WarZone）：<b>纯计算 + 不可变快照 + 查询/发布契约</b>。
 *
 * <p><b>定位</b>：回答两个问题 ——「某个时刻、某个用途下，哪些服在同一个战区」与
 * 「这个结果是哪个版本、凭什么算出来的」。前者是查询，后者是版本身份与摘要。
 *
 * <p><b>为什么是「用途（purpose）」而不是一个全局「当前战区」</b>：不同业务要的划分不同
 * （排行、跨服活动……），而「全局当前战区」会让两套划分互相覆盖。用途是<b>配置数据</b>
 * （字符串），不是枚举 —— 否则框架会变成旧玩法 tag 的另一张硬编码表（任务书 §8.3）。
 *
 * <p><b>三个必须成立的性质</b>（都有用例守着）：
 * <ul>
 *   <li>同一 {@code (purpose, snapshotVersion)} 在任何进程算出的成员与 {@code digest} 相同；</li>
 *   <li>同一 purpose 的同一时刻<b>最多一个</b>版本可用（区间不含糊）；</li>
 *   <li>被排除的服必须带原因 —— 「少了一个服」比「多了一个服」更难查。</li>
 * </ul>
 *
 * <p><b>时间从哪来</b>：所有「当前时间」都是显式参数（{@code basisMs} / {@code atMs}），
 * 类型里不出现 {@code System.currentTimeMillis()}。开服天数按 {@code basisMs} 判断而不是
 * 按任务运行时刻 —— 提前一天准备时，用运行时刻会把「活动开始时已满足开服天数」的服错误排除。
 *
 * <p><b>并发</b>：{@link com.zyd.game.misc.warzone.WarZoneSnapshot} 与
 * {@link com.zyd.game.misc.warzone.PartitionPlan} 不可变；计算器
 * {@link com.zyd.game.misc.warzone.WarZonePartitionCalculator} 无状态可共享；
 * 发布侧的并发语义由仓储契约实现方负责（本包不提供静态单例）。
 */
package com.zyd.game.misc.warzone;
