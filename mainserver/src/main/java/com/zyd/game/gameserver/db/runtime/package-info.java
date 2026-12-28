/**
 * 数据库<b>运行期</b>：连接池 + {@code Db} 查询门面 + 库组选库入口。
 *
 * <p><b>定位</b>：退出外部数据库访问层（{@code dbconnector}）的 S3 产物，对应外部的
 * {@code Db} / {@code DbGroup} / {@code DbManager}。施工计划见 {@code archive/plans/done/dbconnector-exit-plan.md}。
 *
 * <p><b>分层</b>：
 * <ul>
 *   <li>{@code db.config} —— 读配置树（不建连接）；</li>
 *   <li>{@code db.group} —— 选库算法（纯函数，与外部逐 id 对照过）；</li>
 *   <li>{@code db.runtime}（本包）—— 建池、发 SQL、把两者接起来。</li>
 * </ul>
 *
 * <p><b>依赖方向</b>（实测）：{@code db.config} + {@code db.group} + {@code data-support}（Hikari 装配）
 * + JDBC。不依赖任何外部构件类型 —— S4 切换前它就是「已就绪但未接线」。
 *
 * <p><b>必须知道的边界</b>：
 * <ul>
 *   <li>本包<b>不开显式事务</b>（游戏服约定，单语句自动提交）；</li>
 *   <li>一个库配多个连接池（主从）时<b>启动期失败</b>，不悄悄只连主库；</li>
 *   <li>SQL 异常包成 {@code IllegalStateException}，消息带库名与 SQL、<b>不带参数值</b>；</li>
 *   <li>{@code DbGroup#getDb} 可能返回 {@code null}（分片键合法但库没登记）—— 调用方必须判空。</li>
 * </ul>
 *
 * <p><b>并发</b>：{@code DbManager} 的 init/destroy 串行化；{@code JdbcDb} 无状态；库组不可变。
 */
package com.zyd.game.gameserver.db.runtime;
