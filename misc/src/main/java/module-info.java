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
 * <h2>为什么这里只有自有 requires</h2>
 * 本模块的业务代码只用 {@code java.base} 与<b>自有模块</b>。这不是「零第三方依赖」的洁癖，
 * 而是为了守住一条真实的边界：<b>查询测试样例（GM）不要求游戏服资源库凭据、也不启动引擎</b>。
 * 一旦有人往这里加引擎 / 传输 / 日志实现 / 协议库，这条边界就会在「GM 进程连不上库」时
 * 以很难归因的方式失效（见 {@code MiscClasspathIsolationTest} 的禁用清单）。
 *
 * <p><b>数据访问是例外，且是显式依赖</b>：{@code misc.config} 与 {@code misc.objectstorage}
 * 要读写表，所以 {@code requires com.zyd.game.data}（JDBC 薄封装 + 连接池 + Redis 客户端）。
 * 它带来 HikariCP / Jedis / slf4j 三个第三方构件 —— 这是有意的：misc 是游戏服 / GM / 跨服 /
 * 战斗服共用的模块，数据访问是这些角色共同的能力。连接仍由组合根注入，本模块**不持有连接**。
 *
 * <h2>四个包为什么这样分</h2>
 * <ul>
 *   <li>{@code zone} —— 输入（只读目录：身份、合服映射、开服信息）；</li>
 *   <li>{@code warzone} —— 纯计算与不可变结果（规则、预览、快照、查询）；</li>
 *   <li>{@code warzone.placement}（2026-12-07 新增）—— <b>物理承载分片</b>：把每个逻辑战区指派给一台
 *       跨服进程。与 {@code warzone} 的分工是「内层决定哪些服一起玩，外层决定由谁承载」，
 *       两层都是纯计算。{@code STANDBY} 不参与自动分片；显式指定可钉住某组或某段区服，
 *       但禁止把一个逻辑战区拆到两台节点上。</li>
 *   <li>{@code warzone.publish} —— 写入侧契约（仓储 + 发布服务 + 结果）。
 *       与 {@code warzone} 分开是因为它的实现者必须做持久化事务，而计算侧必须零依赖 ——
 *      混在一个包里会让「我只想算一下」的调用方看到一堆存储接口；</li>
 *   <li>{@code item}（2026-11-24 重新划分）—— <b>物品的共享模型</b>：类型、定义、数量、
 *       结果码与定义文件解析。<b>写侧已移到 {@code mainserver} 的
 *       {@code com.zyd.game.gameserver.user.item}</b>：库存属于用户，只有拥有该用户的游戏服
 *       能装配仓储。本模块保留共享描述，让 GM / 跨服能展示与结算，但拿不到写入权力，
 *       理由同 {@code warzone} 与 {@code warzone.publish} 的读写分离。</li>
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
 *   <li>{@code gameplayconfig}（2026-11-20 新增）—— <b>玩法配置的版本与内容</b>：让客户端只比版本、
 *       不必每次登录拉全量。与 {@code config} 分开是因为那两张表只读、列由既有迁移链维护，
 *       而玩法配置是 game-platform 自己的表、必须走发布。读与写分成两个接口，
 *       理由同 {@code warzone} 与 {@code warzone.publish}：游戏服的组合根只引只读那个。</li>
 *   <li>{@code configparam}（2026-11-27 新增）—— <b>运营参数的只读读取</b>（{@code config_param} 的 base +
 *       {@code config_override} 的临时覆盖，合并成生效值）。与 {@code gameplayconfig} 分开：
 *       那一族是「按版本下发给客户端」的玩法配置，这一族是「运维随时改、不必发版」的参数，
 *       两者的失效判据完全不同（版本号 vs 到期时刻），混在一起会让刷新时机只能取其中一个。
 *       本包<b>只读</b>：写 base 的是导出流程，写覆盖的是 GM 的接口。</li>
 *   <li>{@code configparam.publish}（2026-11-27 新增）—— <b>运营参数覆盖的写入</b>
 *       （{@code config_override}）。与 {@code configparam} 分开的理由同
 *       {@code warzone} 与 {@code warzone.publish}：游戏服只需要读，让它在编译期就拿不到
 *       写覆盖的能力，比靠评审盯「别调这个方法」可靠。</li>
 *   <li>{@code writebehind}（2026-11-29 新增）—— <b>通用的「攒内存 + 批量落库」抽象</b>：
 *       固定节拍 + 每模块自己的间隔（运营参数可热改）+ 失败/积压告警 + 关服带重试排空 +
 *       落盘兜底与启动补写。抽出来是因为「每个模块各写一份定时刷」会让节奏硬编码、
 *       日志格式各不相同、兜底有的有有的没有，而运维要按同一套判据看它们。</li>
 *   <li>{@code item.reconcile}（2026-11-30 新增）—— <b>物品崩溃窗口的只读对账 CLI</b>：
 *       离线比对 GM {@code gm_item_command} 与游戏服 {@code user_item_command}/{@code user_item_ledger}，
 *       落盘 {@code reconcile.tsv} 与 {@code summary.txt}，绝不自动改库或补发。</li>
 *   <li>{@code mail.retention}（2026-12-02 新增）—— <b>邮件保留清理 CLI</b>：按「到期时刻」把过期很久的
 *       {@code user_mail} 行先归档成 TSV 再批量删除。默认 dry-run，只有 {@code --apply} 才删；
 *       与 {@code item.reconcile} 相反 —— 它<b>会删</b>，但删的只是玩家再也看不到、领不到的行。</li>
 * </ul>
 *
 * @see com.zyd.game.misc.key
 * @see com.zyd.game.misc.consts
 * @see com.zyd.game.misc.zone
 * @see com.zyd.game.misc.warzone
 * @see com.zyd.game.misc.warzone.publish
 * @see com.zyd.game.misc.warzone.sync
 * @see com.zyd.game.misc.gameplayconfig
 * @see com.zyd.game.misc.configparam
 * @see com.zyd.game.misc.configparam.publish
 * @see com.zyd.game.misc.writebehind
 * @see com.zyd.game.misc.storage
 * @see com.zyd.game.misc.item.reconcile
 * @see com.zyd.game.misc.mail.retention
 */
module com.zyd.game.misc {

    /** 数据访问层（JDBC 薄封装 + 连接池 + Redis）：供 {@code misc.config} / {@code misc.objectstorage} / {@code misc.gameplayconfig}。 */
    requires com.zyd.game.data;

    /**
     * 运营参数快照（{@code params.jsonl}）的行类型与解析/判重：
     * {@code misc.configparam.publish} 的写入器接收的就是它的行对象，GM 的「读文件一键发布」
     * 也用同一份解析规则。该模块只依赖 gson，不引入存储或通信构件。
     */
    requires com.zyd.game.config.tables;

    /**
     * JSONL 落盘兜底（{@code misc.writebehind.SpillFormat}）用它做序列化。
     * gson 2.8.6 起自带 module-info，模块名是 {@code com.google.gson}（不是按文件名推导的 gson）。
     */
    requires com.google.gson;

    /**
     * JDK 模块，不是第三方：{@code misc.objectstorage} 直接用 {@code java.sql} 类型
     * （{@code Blob} / {@code ResultSet}），{@code misc.config} 的 {@code JdbcConfigRowSource}
     * 要读 {@code ResultSet} 的列元数据（{@code getMetaData().getColumnCount()}）。
     */
    requires java.sql;

    exports com.zyd.game.misc.key;
    exports com.zyd.game.misc.consts;
    exports com.zyd.game.misc.config;
    exports com.zyd.game.misc.gameplayconfig;
    exports com.zyd.game.misc.configparam;
    exports com.zyd.game.misc.appconfig;
    exports com.zyd.game.misc.configsnapshot;
    exports com.zyd.game.misc.configparam.publish;
    exports com.zyd.game.misc.writebehind;
    exports com.zyd.game.misc.storage;
    exports com.zyd.game.misc.storage.snapshot;
    exports com.zyd.game.misc.storage.append;
    exports com.zyd.game.misc.item;
    exports com.zyd.game.misc.item.reconcile;
    exports com.zyd.game.misc.item.retention;
    exports com.zyd.game.misc.observation.permit;
    exports com.zyd.game.misc.mail;
    exports com.zyd.game.misc.mail.broadcast;
    exports com.zyd.game.misc.mail.retention;
    exports com.zyd.game.misc.id;
    exports com.zyd.game.misc.time;
    exports com.zyd.game.misc.objectstorage;
    exports com.zyd.game.misc.zone;
    exports com.zyd.game.misc.node;
    exports com.zyd.game.misc.warzone;
    exports com.zyd.game.misc.warzone.placement;
    exports com.zyd.game.misc.warzone.lease;
    exports com.zyd.game.misc.warzone.publish;
    exports com.zyd.game.misc.warzone.sync;

    /** 通用房间框架（纯逻辑核心 / 运行时端口 / 游戏插件 SPI）。 */
    exports com.zyd.game.misc.room.core;
    exports com.zyd.game.misc.room.runtime;
    exports com.zyd.game.misc.room.plugin;
}
