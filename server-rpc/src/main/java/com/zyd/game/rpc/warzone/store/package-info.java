/**
 * 战区已发布结果的<b>JDBC 存储实现</b>（{@code WarZoneRepository} + {@code WarZoneQuery}）。
 *
 * <p><b>定位</b>：这是「受控发布角色 / GM 进程」的组合根会装配的适配器，不是游戏服用的。
 * 游戏服只读自己本地缓存（{@code misc.warzone.sync}），不连这个库。
 *
 * <p><b>只依赖 {@code java.sql}</b>：本模块不声明任何 JDBC 驱动依赖（MySQL Connector/J 是 GPL-2.0，
 * 与本工程许可不兼容），驱动由部署方在运行期提供，本模块只面向 {@link javax.sql.DataSource} 编程。
 *
 * <p><b>三条由本实现负责的契约</b>（都在 {@code WarZoneRepository} 的 javadoc 里，这里只说落地点）：
 * <ul>
 *   <li><b>版本号由存储分配</b>：靠 {@code warzone_revision} 的定位行 + {@code SELECT ... FOR UPDATE}
 *       串行化，版本号 = 该用途已分配的最大值 + 1。JVM 自增在重启后归零，会让两份内容自称同一版本；</li>
 *   <li><b>先判幂等、再判乐观锁</b>：内容（{@code PeriodKey + Digest}）与当前最新版本一致时直接返回已有版本，
 *       <b>不写</b>；否则才比较修订号。写反了，「响应已提交但响应丢失」的重试会一直冲突；</li>
 *   <li><b>生效区间衔接</b>：新版本写入时把上一版本的 {@code EffectiveToMs} 从 {@code -1} 落成新版本起点，
 *       规则只在 {@code misc} 的 {@code EffectiveWindows} 里实现一次。</li>
 * </ul>
 *
 * <p><b>事务边界</b>：{@code append} 整段在一个事务里（定位行加锁 → 读最新 → 判幂等/修订号 → 写记录与成员 →
 * 关上一版本 → 更新定位行）。任何一步失败都回滚，绝不留下「版本号已用掉但记录没写」的空洞。
 *
 * <p><b>并发</b>：每个方法各取一条连接（连接池负责复用）；{@code append} 的串行化在数据库侧，
 * 不靠 JVM 锁 —— 多实例部署时 JVM 锁没有任何作用。
 *
 * <p><b>表结构</b>：{@code game-platform/db/schema/10-platform_warzone.schema.sql}（四张表）；结构说明见
 * {@code game-platform/docs/reference/database-schema.md} §7。
 */
package com.zyd.game.rpc.warzone.store;
