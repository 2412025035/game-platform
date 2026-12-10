/**
 * <b>数据库访问层的自有实现</b>：配置树、选库、建池、查询门面，以及建池前的两道体检。
 *
 * <p><b>定位</b>：2026-11-19 之前这一层由外部 {@code dbconnector} 提供（它没有 licenses 声明 ——
 * 没有声明 = 默认保留所有权利 = 不可再分发，是发行阻断）。现在换成自有实现，包结构按职责切开：
 * <ul>
 *   <li>{@link com.zyd.game.gameserver.db.DbNames} —— 库组名与库别名的字面量常量。
 *       值是资源库 {@code LogicDbSource.GroupName} / {@code AliasName} 里的字符串，
 *       <b>一个都不能改</b>；</li>
 *   <li>{@code db.conf}（{@link com.zyd.game.gameserver.db.conf.ScopedConf}）—— 配置表的优先级解析
 *       （精确行优先、通配行兜底、按应用范围过滤）；</li>
 *   <li>{@code db.crypto}（{@link com.zyd.game.gameserver.db.crypto.PwdCrypt}）—— 资源库口令解密；</li>
 *   <li>{@code db.config}（{@link com.zyd.game.gameserver.db.config.ResourceDbConfigLoader}）——
 *       把资源库三张表装配成不可变配置树；</li>
 *   <li>{@code db.group}（{@link com.zyd.game.gameserver.db.group.DbSelector}）—— 三种选库算法，
 *       只认库名、不认连接；</li>
 *   <li>{@code db.runtime}（{@link com.zyd.game.gameserver.db.runtime.DbManager} /
 *       {@link com.zyd.game.gameserver.db.runtime.Db}）—— 建池与查询门面；</li>
 *   <li>{@link com.zyd.game.gameserver.db.DbDriverPreflight} /
 *       {@link com.zyd.game.gameserver.db.DbMonitorPreflight} —— 建池前的两道体检。</li>
 * </ul>
 *
 * <p><b>为什么把「选库算法」与「连接」分开</b>：选库算法能对着外部实现逐 id 对照
 * （{@code DbSelectorParityTest}），前提是它不碰连接。分开之后「选错库」与「连接坏了」
 * 是两类不同的失败，排障时不会混。
 *
 * <p><b>两道体检的顺序为什么在建池之前</b>：
 * <ul>
 *   <li>驱动体检在前：建池是按配置里的驱动列建的，驱动加载不到时报的是
 *       「Failed to load driver class ...」，看不出「驱动列与 classpath 不一致」这个根因；</li>
 *   <li>监控体检也在前：{@code enableJdbcMonitor=true} 时外部实现会把驱动换成
 *       {@code com.p6spy.engine.spy.P6SpyDriver}、URL 换成 {@code jdbc:p6spy:...}。
 *       等到建池才失败，报的是「没有任何驱动能处理这个 URL」，指不到是哪一行配置要的监控。
 *       本工程已退出 {@code jdbcmonitor} / {@code p6spy}，所以这一项<b>一律</b>在建池前失败并指名库组/库。
 *       注意：{@code p6spy} 是<b>开发期</b>的 SQL 排查工具（打印真正执行的 SQL 与耗时），
 *       不是运行期能力 —— 共享 / 生产配置里应保持 {@code enableJdbcMonitor=false}。</li>
 * </ul>
 *
 * <p><b>边界（必须知道）</b>：
 * <ul>
 *   <li>本包<b>不改数据库</b>：体检只记日志。自动 UPDATE 生产配置会让「谁动了配置」无从追溯；</li>
 *   <li>库组配置里的 {@code dbGroupClassName} / {@code connPoolClassName} 仍是<b>数据</b>
 *       （值形如 {@code com.zyd.game.gameserver.db.runtime.SingleDbGroup}）：选库按类名<b>后缀</b>分派，
 *       建池固定走 {@code DbManager} + {@code data-support}。所以 {@code connPoolClassName} 这一列
 *       现在<b>不参与建池</b>，改了也没效果；</li>
 *   <li>{@code DbGroup#getDb(long)} <b>可能返回 {@code null}</b>（id 合法但库没登记）。
 *       这是与外部实现一致的失败语义，调用方必须判空。</li>
 * </ul>
 *
 * <p><b>并发</b>：配置树与库组构造后只读；连接池的并发语义由 Hikari 保证；
 * 体检只在启动期单线程调一次。
 */
package com.zyd.game.gameserver.db;
