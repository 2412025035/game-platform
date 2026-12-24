package com.zyd.game.misc.storage;

/**
 * <b>平台自有表的写模式声明</b>：一张表一个模式，写在这里就是写死在平台范围内。
 *
 * <h2>为什么声明在 misc 而不是各进程的组合根</h2>
 * 「这张表能不能延迟刷」是表的设计属性，不是某个进程的偏好。声明放在共享模块里，
 * 游戏服、GM、跨服进程看到的是同一份；如果各写一份，某天两个进程对同一张表给出不同模式，
 * 表现就是「同一行被两种语义写」—— 那正是这套设计要禁的。
 *
 * <h2>为什么可以重复调用</h2>
 * 每个进程的启动链都会调 {@link #ensureRegistered()}；用例也会在清空登记表后调它。
 * 所以登记用 {@link TableWritePolicy#registerIfAbsent}：声明相同则复用，不同则当场报错。
 *
 * <h2>登记范围</h2>
 * 当前覆盖 {@code db/schema} 里平台自己写的四份表：{@code 10-platform-warzone}、
 * {@code 11-platform-config}、{@code 13-platform-gm}、{@code 20-player-schema}。
 * {@code 05-resource-schema}（资源库）与 {@code 90-external-schema-mirror}（外部工程镜像）
 * 不在本批 —— 前者由既有的资源库读写路径管理，后者不归平台写。
 * 覆盖面由 {@code StorageModeCoverageTest} 守着：schema 里多一张表而这里没登记，用例会红。
 */
public final class PlatformWriteModes {

    private PlatformWriteModes() {
    }

    /**
     * 确保声明已登记（幂等）。
     *
     * <p>启动链与仓储构造点都可以调用；它只做几十次 map 写入，代价可以忽略。
     */
    public static void ensureRegistered() {
        registerAll();
    }

    /**
     * 登记全部平台表。
     *
     * <p>与 {@link #ensureRegistered()} 相同，保留两个名字是为了让调用点的意图更清楚：
     * 启动链用 {@code ensureRegistered}，守卫用例用 {@code registerAll}。
     */
    public static void registerAll() {
        // 10-platform-warzone：跨区活动发布，GM 发布后各节点要立刻看到。
        immediate("warzone_publication", "跨区活动发布：发布后各节点立刻可见");
        immediate("warzone_revision", "跨区活动版本：发布流程写入，立刻可见");
        immediate("warzone_publication_zone", "活动覆盖区服：随发布一起生效");
        immediate("warzone_publication_resource", "活动资源：随发布一起生效");
        immediate("warzone_rule", "活动规则：按版本发布，立刻可见");
        immediate("warzone_rule_group", "活动规则分组：随规则一起生效");

        // 10-platform-warzone：物理承载分片（2026-12-07）。全部 IMMEDIATE ——
        // 跨服节点注册、租约、承载方案都是「写入后别的进程立刻要看见」的状态；
        // 延迟刷会让「刚接管的节点读不到自己的租约」这种错误成为可能。
        immediate("cross_node_registry", "跨服节点目录：注册/心跳写入后其它进程立刻要能路由");
        immediate("cross_placement_policy", "承载策略：GM 改完下一轮计算立刻要用新值");
        immediate("cross_placement_revision", "承载方案版本分配：发布流程写入，立刻可见");
        immediate("cross_placement_publication", "承载方案发布记录：发布后立刻可见");
        immediate("cross_placement_group", "承载方案落点：随发布一起生效");
        immediate("cross_shard_lease", "跨服租约：所有权与代次必须跨进程立刻可见（判脑裂靠它）");

        // 11-platform-config：玩法配置与运营参数。
        immediate("gameplay_config_version", "玩法配置版本：导出流程写入，客户端按版本号拉取");
        immediate("gameplay_config", "玩法配置内容：按版本发布，写后立刻可读");
        immediate("config_param", "运营参数：写侧是导出流程或 GM 一键发布（两条路都是单条 SQL），读侧有缓存、刷新后才换");
        immediate("config_override", "运营参数覆盖：GM 改完要立刻生效");
        immediate("config_snapshot", "内容表快照发布：GM 上传/切换生效后，游戏服立刻要能读到");
        TableWritePolicy.registerIfAbsent("config_param_publish", WriteMode.IMMEDIATE,
                WriteSemantics.APPEND, 0L,
                "运营参数发布记录：每次一键发布一行，只追加；与 base 同一个事务写入，事后按批次追责");

        // 11-platform-config：GM 可改的通用配置（2026-12-10，config-strategy §9.3）。
        // 写侧是 GM/export 的单条 SQL，读侧有周期刷新；延迟刷会让「GM 改完、游戏服读到旧值」
        // 的时间窗不可控，所以三张表都 IMMEDIATE。
        immediate("app_config", "通用配置：GM/export 单条写入，读侧按版本号周期刷新");
        immediate("app_config_version", "通用配置版本行：与 app_config 同事务 +1，读侧靠它判断是否拉全量");
        TableWritePolicy.registerIfAbsent("app_config_publish", WriteMode.IMMEDIATE,
                WriteSemantics.APPEND, 0L,
                "通用配置发布记录：每次一键发布一行，只追加；事后按批次追责");

        // 13-platform-gm：GM 审计与受理状态机。
        TableWritePolicy.registerIfAbsent("gm_audit_log", WriteMode.IMMEDIATE,
                WriteSemantics.APPEND, 0L, "GM 操作审计：留痕必须立刻可查");
        // actor 额度扩容记录（2026-12-08）：游戏服写、GM 只读。
        // APPEND-ONLY 而不是 IMMEDIATE：它不参与任何业务判定，晚 1 秒落库无所谓；
        // 而写它的是「周期上报线程的回调」，同步写库会把上报停摆（见 misc 的
        // PermitExpansionEventWriter 类注释）。最大陈旧度取 0：这条链路自己带批量刷库节奏，
        // 不需要再被 write-behind 二次延迟。
        TableWritePolicy.registerIfAbsent("actor_permit_expansion_log", WriteMode.APPEND_ONLY,
                WriteSemantics.APPEND, 0L,
                "actor 额度扩容记录：每行一次已发生的扩容，只追加；GM 只读展示，不参与业务判定");
        immediate("gm_item_command", "发放受理状态机：跨进程按命令查状态，同一行会被更新");
        // 读表刷库记录（2026-12-10）：GM 每次上传的每张表一行，只追加。
        TableWritePolicy.registerIfAbsent("table_reload_log", WriteMode.APPEND_ONLY,
                WriteSemantics.APPEND, 0L,
                "读表刷库记录：每张表一行，只追加；与数据刷新不是同一个事务，所以写失败要单独告警");
        immediate("user_mail_outbox", "GM 发信 outbox：状态机会更新同一行，跨进程可见");
        immediate("mail_broadcast", "全服邮件模板：GM 发布/停止后 mainserver 立刻要读到");
        immediate("mail_broadcast_zone", "全服邮件冻结的原始区范围：读路径每次判定都依赖");
        // 审批规则（2026-12-14）：运营在 GM 后台改，写路径是「整表删除 + 重插」（JdbcGmApprovalRuleStore）。
        // IMMEDIATE：规则是审批判定的唯一运行期来源，改完必须马上对下一次受理生效。
        immediate("gm_approval_rule", "审批阈值规则：运营整表改完后，下一次受理必须立刻使用新规则");
        // 审批证据（2026-12-14）：PENDING / APPROVED / DENIED / SUPERSEDED 各一行，只增不改
        // （JdbcGmItemApprovalStore 没有 UPDATE/DELETE，唯一键 Uk_FinalCommand 防重复决定）。
        // APPEND_ONLY：它不参与业务判定（判定读的是 gm_item_command），晚一点落库无所谓；
        // 最大陈旧度取 0：写侧自己在受理/决定时刷，不需要 write-behind 再延迟。
        TableWritePolicy.registerIfAbsent("gm_item_approval", WriteMode.APPEND_ONLY,
                WriteSemantics.APPEND, 0L,
                "审批证据：每次受理/决定一行，只追加；追责用，不参与业务判定");

        // 20-player-schema：玩家资产与邮箱。
        TableWritePolicy.registerIfAbsent("user_item", WriteMode.SNAPSHOT,
                WriteSemantics.ABSOLUTE, 10_000L,
                "玩家物品余额：高频、读走缓存；单所有者，下线/交接前落库");
        TableWritePolicy.registerIfAbsent("user_item_ledger", WriteMode.APPEND_ONLY,
                WriteSemantics.APPEND, 10_000L,
                "物品审计流水：只追加，靠唯一键幂等；读只用于对账");
        TableWritePolicy.registerIfAbsent("user_item_command", WriteMode.APPEND_ONLY,
                WriteSemantics.APPEND, 10_000L,
                "命令判重：只追加，靠主键幂等；判重读内存+库");
        // 风控行为信号（2026-12-16）：只追加的事实行，不参与任何业务判定；
        // 晚一点落库无所谓，但绝不能反过来阻塞玩家请求，所以走 APPEND_ONLY 的异步批量写。
        TableWritePolicy.registerIfAbsent("risk_signal_log", WriteMode.APPEND_ONLY,
                WriteSemantics.APPEND, 0L,
                "风控行为信号：只追加，靠主键幂等；供离线评分与溯源，不参与在线判定");
        // 跨服结算入账（2026-12-23，P3）：判重身份行，先写它再加分。
        // IMMEDIATE：重投 / 切主后的重复投递可能在另一个线程、甚至另一个进程里查同一对
        // (RoundId, UserId)；延迟刷会让第二次投递查不到第一次的记录，于是重复加分。
        immediate("user_settlement", "结算入账判重：唯一键行必须立刻可见，否则重投会重复加分");
        immediate("user_mail", "玩家邮箱：跨进程按 id 查、领取标记必须立刻可见");
        immediate("user_mail_seq", "玩家邮箱持久发号：CAS 取号必须立即对其他写者可见");
        immediate("mail_broadcast_state", "全服邮件已读/领取状态：条件更新必须立刻可见");
        // GM 风控审核台（2026-12-16/19）：都是低频人工操作，必须立刻可见（两个 GM 同时处理
        // 同一条线索靠条件更新决出唯一赢家）；证据与流水只增不改。
        immediate("risk_review", "待审线索：处理状态的条件更新必须立刻对其他 GM 可见");
        immediate("risk_whitelist", "白名单：加了就要在下一次判定生效，撤销同理");
        immediate("risk_appeal", "玩家申诉：接受/驳回的条件更新必须唯一胜出");
        immediate("risk_action", "处置流水：只增不改，处置下发前必须已落库");
        immediate("risk_login_deny", "登录拒绝：loginserver 按镜像立刻拒绝，撤销也必须立刻可见");
    }

    private static void immediate(String table, String reason) {
        TableWritePolicy.registerIfAbsent(table, WriteMode.IMMEDIATE, WriteSemantics.ABSOLUTE, 0L, reason);
    }
}
