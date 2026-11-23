/**
 * 自有的连接池装配与启动期驱动体检。
 *
 * <p><b>定位</b>：把「怎么配 HikariCP」与「建池前看驱动在不在 classpath 上」集中一处，
 * 供所有需要连接池的模块复用。本包<b>不认识</b>任何具体的配置来源（数据库表 / XML / 命令行）：
 * 调用方把 {@code url} / {@code user} / {@code password} / {@code driver} 传进来，
 * 或者把外部配置翻译成 {@link com.zyd.game.jdbc.pool.DriverRef} 再交给体检。
 *
 * <p><b>两个类型各自的职责</b>：
 * <ul>
 *   <li>{@link com.zyd.game.jdbc.pool.HikariPools} —— 建池。与外部实现唯一的差别是
 *       <b>驱动类名缺失或加载不到时不强制指定</b>，交给 JDBC 4 按 URL 自动发现。
 *       目的：让「换驱动」只换 jar，不必改数据库里的驱动列。宽容有边界：
 *       若<b>没有任何驱动认领该 URL 前缀</b>（例如开了 JDBC 监控却没放 P6Spy），
 *       建池期就抛 {@code IllegalStateException}，而不是建出一个「每次取连接都失败」的池；</li>
 *   <li>{@link com.zyd.game.jdbc.pool.DriverPreflight} —— 启动期体检。配置里的驱动若在当前
 *       classpath 上加载不到，就在建池之前把「哪个驱动、影响哪些连接、怎么修」一次性写进日志。</li>
 * </ul>
 *
 * <p><b>为什么需要这两个东西</b>：驱动类名常常存在数据库里，而装配连接池时若<b>无条件</b>
 * {@code setDriverClassName(...)}，「库写 MySQL 驱动、包里只有 MariaDB 驱动」的现象是一串
 * 看起来像配置或网络问题的错误（{@code Failed to load driver class ...}），而真相只是两边不一致。
 * 更别扭的是：要知道驱动名就得先连库，而连库又需要驱动名 —— 本包把这条链条切断。
 *
 * <p><b>边界（必须知道）</b>：
 * <ul>
 *   <li>本包<b>不做</b>事务模板 / DAO / 结果映射 —— 那是 {@code jdbc-support} 的事；</li>
 *   <li>本包<b>不改配置</b>：体检只记日志。自动 UPDATE 生产配置会让「谁动了配置」无从追溯；</li>
 *   <li>本包<b>不绑定日志实现</b>：只用 {@code org.slf4j} 的 API，绑定由消费方提供；</li>
 *   <li>本包<b>不引用</b>任何外部数据库构件（连接池配置的读取与翻译由装配层负责），
 *       这样它可以被任何模块依赖而不扩大「不可再分发构件」的依赖面。</li>
 * </ul>
 *
 * <p><b>并发</b>：两个类型都是纯静态工具，无可变状态；
 * {@code HikariDataSource} 的连接并发语义由 Hikari 保证。
 */
package com.zyd.game.jdbc.pool;
