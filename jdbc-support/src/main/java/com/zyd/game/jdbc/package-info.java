/**
 * 自有的 <b>JDBC 薄封装</b>：把「取连接 / 绑参数 / 映射结果 / 事务 / 异常翻译」收在一处，
 * 让存储适配器里只剩 SQL 与业务判定。
 *
 * <p><b>定位</b>：这是<b>内部实现层</b>，不是通用框架。使用方式是
 * {@code new Jdbc(dataSource)} 然后 {@code query/update/batch/inTransaction}；
 * 事务内用回调拿到的 {@link com.zyd.game.jdbc.Tx} 执行同一批操作（同一个连接）。
 *
 * <p><b>为什么是回调而不是 ThreadLocal 绑定连接</b>：ThreadLocal 方案在「忘了在事务里调用」
 * 时不会报错，只会悄悄用另一条连接（于是 `SELECT ... FOR UPDATE` 锁不到目标行）。
 * 回调强制调用方拿到 {@code Tx}，用错编译不过。
 *
 * <p><b>异常语义</b>：{@link java.sql.SQLException} 一律翻成
 * {@link com.zyd.game.jdbc.DataAccessException}（带 SQLState / errorCode / SQL 片段）；
 * <b>业务异常原样抛出</b>（例如领域规则抛的 {@code IllegalArgumentException}），
 * 不包一层 —— 包了之后调用方按类型判断的地方会失效。两者都会先回滚。
 *
 * <p><b>谁可以用 {@link com.zyd.game.jdbc.Jdbc#inTransaction}</b>：<b>非游戏服</b>角色 ——
 * 受控发布角色、GM、离线批处理。**游戏服（{@code mainserver}）里不要用**：
 * 游戏服对每条 SQL 的延迟都敏感，事务会把行锁与连接占用时间拉长；那里的原子性优先用
 * 单条 SQL（{@code ON DUPLICATE KEY UPDATE} / 条件更新）解决。
 *
 * <p><b>并发</b>：{@link com.zyd.game.jdbc.Jdbc} 与 {@link com.zyd.game.jdbc.Tx} 都是无状态的
 * （只持有 {@code DataSource} / {@code Connection} 引用），可被多线程共享；
 * 一个 {@code Tx} 只属于一次事务、一个线程。
 */
package com.zyd.game.jdbc;
