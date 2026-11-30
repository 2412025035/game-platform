/**
 * <b>对象存储</b>：把「一个 Java 对象」按 {@code (业务主键, key)} 序列化后存进数据库的 blob 列，
 * 需要时再读回来。适合「整块状态、不需要按字段查询」的数据（离线数据、活动快照、一次性缓存）。
 *
 * <h2>为什么放在公共层</h2>
 * 这不是某个服的业务：游戏服、跨服、发布进程、GM 都可能要存「一整块对象」。
 * 每个服各写一份的结果是<b>序列化格式不兼容</b>（同一个类的两份实现，读不出对方写的字节），
 * 所以端口与序列化只在这里有一份。
 *
 * <h2>它解决什么、不解决什么</h2>
 * <ul>
 *   <li><b>解决</b>：不用为一个「整体读写的对象」设计表结构（几十个字段、频繁加字段的场景）；</li>
 *   <li><b>不解决</b>：按字段查询、按条件统计、跨对象关联 —— 那些老老实实建表。
 *       把查询需求写入 blob 的最后一定是「全表扫 + 内存过滤」。</li>
 * </ul>
 *
 * <h2>三条必须知道的边界</h2>
 * <ul>
 *   <li><b>序列化格式是 JDK 序列化</b>（见 {@link com.zyd.game.misc.objectstorage.ObjectSerializer}）：
 *       改动被存类的字段类型 / {@code serialVersionUID} 会让<b>老数据读不回来</b>。
 *       所以「存进去的类」要当成表结构一样对待；</li>
 *   <li><b>过期是惰性的</b>：到期的行不会自动删，只是读不到。清理要另外做
 *       （否则表会一直长）；</li>
 *   <li><b>blob 不是无限大</b>：单行受 {@code max_allowed_packet} 限制。别把整份配置或大列表写进去。</li>
 * </ul>
 *
 * <h2>连接由组合根给</h2>
 * 本包只认 {@code javax.sql.DataSource}（{@link com.zyd.game.misc.objectstorage.JdbcObjectStorage}），
 * <b>不建池、不选库</b>。高频路径给连接池，低频路径给
 * {@code com.zyd.game.jdbc.DriverManagerDataSource} 即可 —— 选择权在调用方，
 * 这与本模块其它存储端口（{@code misc.config.ConfigRowSource}）是同一套做法。
 *
 * <p><b>依赖方向</b>：只依赖 {@code java.base}、{@code java.sql} 与自有模块
 * {@code com.zyd.game.data}（包 {@code com.zyd.game.jdbc}）。
 * 该模块会带来 HikariCP / Jedis / slf4j —— 这是 {@code misc} 作为多角色共用模块的有意取舍，
 * 但引擎 / 传输 / 协议库仍然不允许进本模块（见 {@code MiscClasspathIsolationTest}）。
 *
 * <p><b>并发</b>：{@link ObjectSerializer} 无可变状态；{@link JdbcObjectStorage} 只读配置字段，
 * 连接的生命周期由 {@code DataSource} 与 {@code Jdbc} 负责。
 */
package com.zyd.game.misc.objectstorage;
