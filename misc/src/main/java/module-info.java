/**
 * 公共领域层：区服目录、战区规则与已发布快照、查询与发布契约。
 *
 * <h2>在模块图中的位置</h2>
 * <pre>
 *   游戏服组合根 ─┐
 *   跨服组合根 ──┼──→ misc（本模块）
 *   GM 查询/管理 ┘
 * </pre>
 * 依赖方向单向：<b>本模块不认识</b> engine、actor、mainserver、windowbench，
 * 也不认识任何存储或通信构件。存储适配器与通信适配器由各角色的组合根提供，
 * 由组合根去 {@code requires} 本模块，而不是反过来。
 *
 * <h2>为什么这里没有第三方 requires</h2>
 * 一个第三方 {@code requires} 都没有，意味着本模块的业务代码只用 {@code java.base} 与<b>自有模块</b>。
 * 这是任务书 §8.2 的验收条件之一：查询夹具的 classpath 不含 mainserver、旧引擎与旧公共库
 * 也能运行，且不启动监听端口、不初始化用户、不要求游戏服资源库凭据。
 * 一旦有人往这里加第三方依赖，会先在模块描述符上看到「这里原本只有自有模块」，
 * 而不是在 pom 里悄悄多出一行 —— 那行会被游戏服、跨服、GM 三个角色同时继承。
 *
 * <p><b>2026-11-12 唯一的自有依赖</b>：{@code com.zyd.game.jdbc}（{@code jdbc-support}），
 * 只给 {@code misc.config} 读配置表用。它是自有模块、只依赖 {@code java.sql}，
 * 所以"零第三方"这条没变；{@code MiscClasspathIsolationTest} 仍然绿。
 * 连接由组合根给，本模块<b>不持有连接</b>。
 *
 * <h2>四个包为什么这样分</h2>
 * <ul>
 *   <li>{@code zone} —— 输入（只读目录：身份、合服映射、开服信息）；</li>
 *   <li>{@code warzone} —— 纯计算与不可变结果（规则、预览、快照、查询）；</li>
 *   <li>{@code warzone.publish} —— 写入侧契约（仓储 + 发布服务 + 结果）。
 *       与 {@code warzone} 分开是因为它的实现者必须做持久化事务，而计算侧必须零依赖 ——
 *       混在一个包里会让「我只想算一下」的调用方看到一堆存储接口；</li>
 *   <li>{@code warzone.sync} —— 只读侧的刷新与预加载（本地缓存 + 就绪判定 + 从来源拉取）。
 *       与 {@code warzone.publish} 分开是因为它<b>没有任何写入 API</b>：
 *       游戏服的组合根只需要引这个包，就不可能在编译期误用发布能力。</li>
 *   <li>{@code key} / {@code consts}（2026-11-12 新增）—— <b>跨角色共享的线上契约常量</b>：
 *       Redis key 的拼装规则与前缀、配置库键名、表达式构建器类型号、防沉迷口径。
 *       它们不属于任何单个服的业务，复制会漂移、反向依赖会破坏依赖方向，所以放公共层。
 *       两个包都只用 {@code java.base}，<b>没有给本模块引入 requires</b>。</li>
 *   <li>{@code time}（2026-11-12 新增）—— <b>时间参数</b>（{@code TimeParam} / {@code TimeParamKey} /
 *       {@code TimeParamProvider}）：区服、合服单元、用户都要提供同一组上下文时间点，
 *       而时间表达式只认识"参数表"。同样只用 {@code java.base}。</li>
 *   <li>{@code objectstorage}（2026-11-18 新增）—— <b>对象存储</b>：把一整块 Java 对象
 *       按 {@code (id, key)} 序列化进数据库 blob 列。放公共层是因为它是<b>跨进程的字节契约</b>：
 *       游戏服、跨服、发布进程各写一份就会「读不出对方写的字节」。连接由组合根给
 *       （只认 {@code DataSource}），本模块不建池。</li>
 * </ul>
 *
 * @see com.zyd.game.misc.key
 * @see com.zyd.game.misc.consts
 * @see com.zyd.game.misc.zone
 * @see com.zyd.game.misc.warzone
 * @see com.zyd.game.misc.warzone.publish
 * @see com.zyd.game.misc.warzone.sync
 */
module com.zyd.game.misc {

    /** 自有 JDBC 薄封装（只依赖 java.sql）：仅供 {@code misc.config} 读配置表。 */
    requires com.zyd.game.jdbc;

    /**
     * JDK 模块，不是第三方：{@code misc.config} 的 {@code JdbcConfigRowSource} 要读
     * {@code ResultSet} 的列元数据（{@code getMetaData().getColumnCount()}），
     * 这样调用方只写 SQL、不必额外报列数。零第三方依赖这条不受影响。
     */
    requires java.sql;

    exports com.zyd.game.misc.key;
    exports com.zyd.game.misc.consts;
    exports com.zyd.game.misc.config;
    exports com.zyd.game.misc.time;
    exports com.zyd.game.misc.objectstorage;
    exports com.zyd.game.misc.zone;
    exports com.zyd.game.misc.warzone;
    exports com.zyd.game.misc.warzone.publish;
    exports com.zyd.game.misc.warzone.sync;
}
