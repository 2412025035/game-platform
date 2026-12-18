/**
 * <b>物品命令记录的保留清理（离线 CLI）</b>：按「受理时刻」批量归档/删除 {@code user_item_command}
 * 的过保留期行。
 *
 * <h2>为什么清理是独立包 + 离线 CLI，而不是游戏服里的定时任务</h2>
 * <ul>
 *   <li><b>它不是业务动作</b>：删除的是已经过了重试窗口的行；没有它业务照常运行，只是表会一直长。
 *       塞进游戏服会让「定时清理」与「玩家写物品」共用同一条执行路径，而后者最怕长时间操作
 *       （分批 DELETE 会持有行锁）。</li>
 *   <li><b>它需要人工确认</b>：默认 dry-run，只有显式 {@code --apply} 才删；这是会削弱判重依据的操作，
 *       保留期给多长必须由运营按重试窗口决定，不该在无人值守的进程里自动发生。</li>
 *   <li><b>它要能先归档</b>：{@code --archive-dir} 会把待删行先写成 TSV 再删，
 *       事后追查「这条命令到底做过没有」靠的就是这份文件。</li>
 * </ul>
 *
 * <h2>删除判据只有一条</h2>
 * {@code CreatedAtMs <= now - 保留天数}。保留天数<b>必须覆盖允许的重试/离线恢复窗口</b>：
 * 记录一删，旧命令就会被当成新命令重新执行（见 {@code reliable-delivery-design-2026-11-24.md} §3.3）。
 *
 * <h2>要逐分片库跑</h2>
 * {@code user_item_command} 在玩家分片 {@code user_z<originZoneId>} 里，
 * 而本工具一次只连一个 {@code --db}。所以清理是「每个 {@code user_z*} 各跑一次」。
 *
 * <h2>与 {@code misc.item.reconcile} 的分工</h2>
 * 对账工具<b>只读</b>，回答「GM 说做了、游戏服到底做没做」；
 * 本工具<b>会删</b>，回答「过了重试窗口的命令记录该不该继续占着表」。两者都不补发任何东西。
 *
 * <p>表结构与索引见 {@code game-platform/db/schema/20-user_z.schema.sql}；
 * 运维步骤见 {@code docs/reference/user-guide.md}。
 */
package com.zyd.game.misc.item.retention;
