package com.zyd.game.actor.pool;

/**
 * 回收面的读数（<b>只读观测出口</b>）。我要求这几项合起来读：单看一个数会得出反结论。
 * <p>
 * 前三个数说明"回收有没有在干活"，后三个数说明"<b>是哪条通道让它干的</b>"。
 * 少掉后三个时，最常见的一类静默失效无法回答：配了数量/压力通道，但没有任何证据表明它被命中过。
 * <table border="1">
 *   <caption>前三个数：回收面的状态</caption>
 *   <tr><th>recyclableMailboxes</th><th>scannedMailboxes</th><th>recycledMailboxes</th><th>读法</th></tr>
 *   <tr><td>0</td><td>不涨</td><td>不涨</td>
 *       <td><b>回收面没有启用</b>：所有 actor 都是 ALWAYS_ALIVE。
 *           这是当前生产配置的画像（{@code lifecycle="ALWAYS_ALIVE"}），
 *           此时扫描一次都不发生 —— 内存随 actor 数单调增长是<b>预期行为</b>，
 *           不是回收坏了</td></tr>
 *   <tr><td>&gt;0</td><td>在涨</td><td>不涨</td>
 *       <td><b>扫描在跑但没人满足条件</b>：要么策略太保守（空闲/离线时长还没到），
 *           要么主体在线表一直返回"在线"</td></tr>
 *   <tr><td>&gt;0</td><td>在涨</td><td>在涨</td>
 *       <td><b>回收在工作</b>。此时若 {@code mailboxCount} 仍持续上升，
 *           说明创建速率 ≥ 回收速率（不是回收没生效）</td></tr>
 * </table>
 * <table border="1">
 *   <caption>后三个数：哪条触发通道在动作（语义都是"请求扫描的次数"）</caption>
 *   <tr><th>观察</th><th>结论与动作</th></tr>
 *   <tr><td>{@code triggeredByCount == 0}</td>
 *       <td>数量通道<b>一次都没命中</b>：阈值/增长门槛太高（或该通道没启用）。
 *           要么调低，要么承认它是死配置并删掉</td></tr>
 *   <tr><td>{@code triggeredByPressure} 在涨而 {@code recycledMailboxes} 不涨</td>
 *       <td>压力判据与"该不该回收"<b>弱相关</b>：压力通道用的是<b>瞬时资源占用</b>，
 *           而 IO 型业务下窗口长期贴顶（"忙"不等于"这些 actor 该回收"）。
 *           实测（2026-09-24，12 核、窗口 64、128 actor、10ms 模拟 IO、中位数 of 3）：
 *           候选都忙时 {@code pressure=2} / {@code scanned=1479} / {@code recycled=0}；
 *           混合负载（56 忙 + 8 空闲候选）下它确实把回收从 30038ms 提前到 10045ms
 *           —— 提前量上界 = {@code min(压力冷却, 扫描节拍) − 空闲门槛}。
 *           因此：<b>加大冷却只减代价、不减收益</b>（冷却 10s→1s 时触发 2→10、回收仍为 0）；
 *           要"更早回收"应先调小扫描节拍（与负载形状无关），
 *           要"触发即有用"则改判据（例如"回收候选占比 / 邮箱数上限"）。
 *           实测台与全部数据见 {@code archive/module-docs/actor-virtual/actor-stateful-design.md} §25.11 与
 *           {@code platform-results/2026-09-24_182022-recycle-pressure/}。</td></tr>
 *   <tr><td>{@code triggeredByTick} 在涨而 {@code scannedMailboxes} 不涨</td>
 *       <td>触发到了但<b>没扫成</b>：看扫描互斥/时间预算/回收线程是否被别的 runtime 占满
 *           （控制面定时池只有 2 个线程，服务所有 runtime）</td></tr>
 *   <tr><td>三个都为 0 而 {@code recyclableMailboxes &gt; 0}</td>
 *       <td><b>触发通道没在工作</b>：回收线程未启动（{@code future == null}）或信号没到扫描线程。
 *           这是"配了回收却永远不收"的最直接证据</td></tr>
 * </table>
 * <p>
 * 为什么要拆成顶层类型：{@link ActorRuntimeStats} 是"档位整体画像"，
 * 本记录是"回收面画像"，两者的读者与判据表都不同（前者看背压与执行器，
 * 后者看回收是否真的在动）。原先嵌在里面的后果是判据表被埋在 30 行字段列表中间，
 * 想改回收判据的人要先翻过 {@code ActorRuntimeStats} 的全部成员。
 *
 * @param recyclableMailboxes 当前"要求回收的邮箱"个数（0 = 回收面没有工作可做）
 * @param scannedMailboxes    累计已扫描条数（每轮按本批条数累加，不是每条 +1）
 * @param recycledMailboxes   因生命周期策略判定通过而被摘除的邮箱累计数
 *                            （不含模块卸载 / 强制丢弃，那两条与"回收"不是一回事）
 * @param triggeredByTick     周期节拍请求扫描的次数（只统计周期任务，立即扫描不冒充）
 * @param triggeredByCount    数量通道（actor 数增长）请求扫描的次数
 * @param triggeredByPressure 压力通道（许可使用率 / ready 队列占用率）请求扫描的次数
 */
public record ActorRecycleStats(
        int recyclableMailboxes,
        long scannedMailboxes,
        long recycledMailboxes,
        long triggeredByTick,
        long triggeredByCount,
        long triggeredByPressure
) {
    /**
     * 一行摘要。我把三条通道的触发计数都放进去，好让"配了却没生效"直接看得出来。
     */
    public String summary() {
        return "recyclable=" + recyclableMailboxes
                + ", scanned=" + scannedMailboxes
                + ", recycled=" + recycledMailboxes
                + ", triggered={tick=" + triggeredByTick
                + ", count=" + triggeredByCount
                + ", pressure=" + triggeredByPressure + "}";
    }
}