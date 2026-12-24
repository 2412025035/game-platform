package com.zyd.game.gameserver.user.item;

import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.gameserver.module.item.JsonlItemCatalog;
import com.zyd.game.gameserver.scheduler.JobContext;
import com.zyd.game.gameserver.scheduler.ScheduleType;
import com.zyd.game.gameserver.scheduler.SchedulerManager;
import com.zyd.game.gameserver.user.mail.MailboxRuntime;
import com.zyd.game.gameserver.user.settlement.JdbcSettlementRecordStore;
import com.zyd.game.gameserver.user.settlement.SettlementRuntime;
import com.zyd.game.gameserver.user.settlement.SettlementService;
import com.zyd.game.gameserver.zone.ZoneService;
import com.zyd.game.gameserver.writebehind.FlushRuntime;
import com.zyd.game.gameserver.writebehind.GameParamsFlushSource;
import com.zyd.game.misc.storage.append.AppendOnlyJournal;
import com.zyd.game.misc.storage.append.JournalCodec;
import com.zyd.game.misc.storage.append.Outbox;
import com.zyd.game.misc.storage.snapshot.SnapshotStore;
import com.zyd.game.misc.writebehind.FlushRegistry;
import com.zyd.game.misc.writebehind.FlushSpill;

/**
 * <b>物品库扩展</b>：余额快照、命令 / 流水追加日志、写服务装配与 write-behind 刷库。
 *
 * <p><b>yaml 顺序约束（重要）</b>：本扩展必须排在 {@code MailboxExtension} 与
 * {@code PeerExtension} <b>之前</b> init —— 邮箱 init 时要从 {@link UserItemRuntime} 取写服务与
 * 余额快照的 {@code flushOwner}，互调操作登记也要读同一个 holder。destroy 由引擎按 yaml 逆序执行：
 * 互调入站（peer）与邮箱先关闭，本扩展才排空 / 关池，不会有新调用打到正在拆的物品服务上。
 *
 * <p><b>失败方向是「物品操作明确不可用」，不是启动失败</b>：物品库配置坏了只影响物品链路
 * （快照查询回 {@code ITEM_STORE_NOT_CONFIGURED}、写操作不登记），踢人 / 登录 / 跨服不受影响。
 * 配置读取的异常在这里 catch 并记 ERROR；其余装配异常交给引擎记 {@code extension init error}。
 *
 * <p><b>关服顺序</b>：先 {@link UserItemRuntime#uninstall()}（入站与邮箱先停，不会再有新写入），
 * 再停调度、带重试地排空；预算用尽仍失败则落盘到 {@code item-flush-spill.jsonl}，下次启动补写；
 * 最后关 outbox 与连接池。
 *
 * <p><b>并发</b>：{@code init()}/{@code destroy()} 在引擎生命周期线程上单次调用；
 * 刷库与看门狗跑在调度线程上。
 */
public final class ItemStoreExtension extends Extension {

    /** 刷库节奏的调度节拍（毫秒）：与 {@link FlushRegistry#TICK_MS} 同一个数。 */
    private static final long FLUSH_TICK_MS = FlushRegistry.TICK_MS;

    /**
     * 关服排空的预算（毫秒）：8 秒，够扛住「库重启中」这类抖动的一部分，
     * 又不会把关服拖成分钟级；排空失败后还有 {@link FlushSpill} 兜底。
     * <p><b>与 {@code PlacementExtension} 里的同名常量同值</b>：归属切换的 drain 也用这个预算。
     */
    private static final long FLUSH_DRAIN_BUDGET_MS = 8_000L;

    /** 看门狗周期：5 秒（只读状态 + 最多每分钟一条 WARN，开销可忽略）。 */
    private static final long FLUSH_WATCHDOG_MS = 5_000L;

    /** 追加日志的内存队列容量（条）。 */
    private static final int JOURNAL_CAPACITY = 50_000;

    /** 追加日志每次批量写的行数。 */
    private static final int JOURNAL_BATCH = 500;

    /** outbox 单段上限（字节）。 */
    private static final long OUTBOX_SEGMENT_BYTES = 4L * 1024 * 1024;

    /** outbox 全部段的上限（字节）；到顶后队列满会显式失败（不允许静默丢）。 */
    private static final long OUTBOX_MAX_BYTES = 512L * 1024 * 1024;

    /** 物品库配置（{@code null} = 未配置或配置无效）。 */
    private ItemStoreConfig itemStoreConfig;

    /** 物品余额快照（{@code null} = 没有物品库）；它是缓存权威，刷库线程定期写回库。 */
    private SnapshotStore<Long, ItemSnapshot> itemSnapshotStore;

    /** 两个追加日志（命令记录、流水）；关服时在排空之后检查它们的积压并关闭 outbox。 */
    private List<AppendOnlyJournal<?>> itemJournals = List.of();

    /** 两个 outbox（命令记录、流水）；关服时关闭。 */
    private List<Outbox<?>> itemOutboxes = List.of();

    /** 定时刷库任务；关闭时先取消、再排空、最后关池。 */
    private Future<?> itemFlushJob;

    /** 看门狗任务句柄（只读状态、只打日志，不刷库；与刷库任务分开，避免刷库卡住时告警也停了）。 */
    private Future<?> flushWatchdogJob;

    /** 刷库注册表（启动期装、关闭期拆；状态经 {@link FlushRuntime} 对外）。 */
    private FlushRegistry flushRegistry;

    /** 上一次「刷库卡住」告警的时刻（epoch 毫秒）；用于每分钟最多一条。 */
    private volatile long lastFlushStalledWarnMs;

    /**
     * 引擎按类名反射创建，<b>构造签名必须是 {@code (int id)}</b>：
     * {@code ExtensionManager.createExtensionInstance} 用的是 {@code getDeclaredConstructor(int.class)}。
     */
    public ItemStoreExtension(int id) {
        super(id);
    }

    @Override
    public void init() {
        try {
            // 传区服拓扑来源：zone-prefix 模式下玩家资产表按玩家 id 的区号前缀落 user_z<originZoneId>。
            // 用方法引用而不是先取一张表：路由表随热更整份替换，缓存住就会「新区玩家查不到库」。
            itemStoreConfig = ItemStoreConfig.loadConfigured(
                    ZoneService.instance::getUserDbRouteTable).orElse(null);
        } catch (RuntimeException e) {
            itemStoreConfig = null;
            EngineLogger.defaultLog.error("<ItemStoreExtension> 物品库配置无效，本进程的物品快照查询"
                    + "会明确回 ITEM_STORE_NOT_CONFIGURED（踢人、登录与跨服不受影响）：{}", e.getMessage(), e);
        }
        // 写服务的装配与「读快照」同源：都依赖物品库。但写还需要物品定义（JSONL 配置），
        // 所以「可用性」是一个运行期问题，交给 UserItemRuntime 如实报告。
        if (itemStoreConfig != null) {
            // 余额 / 命令记录 / 审计流水共用一个连接池（两个池会让「余额成功、记录失败」的窗口变大）。
            // 余额 / 流水 / 命令记录走同一个路由（分片模式下三者按同一个 userId 落到同一个 user_zN 库）。
            // 每张表各自一个路由实例：目标标识里带表名，共用会把流水聚到「物品」那个键上。
            SnapshotStore<Long, ItemSnapshot> snapshots =
                    new SnapshotStore<>("user_item", itemStoreConfig.snapshotSource());
            SnapshotItemStore store = new SnapshotItemStore(snapshots);

            // 追加日志：命令记录与流水各自一条队列 + 一个 outbox（队列满时落本地文件，库恢复后自动回放）。
            Outbox<CommandRow> commandOutbox = newItemOutbox("command", CommandRow.CODEC);
            Outbox<LedgerRow> ledgerOutbox = newItemOutbox("ledger", LedgerRow.CODEC);
            AppendOnlyJournal<CommandRow> commandJournal = new AppendOnlyJournal<>(
                    "user_item_command",
                    new CommandJournalSink(itemStoreConfig.routerFor("user_item_command")),
                    CommandRow.CODEC, JOURNAL_CAPACITY, JOURNAL_BATCH, commandOutbox);
            AppendOnlyJournal<LedgerRow> ledgerJournal = new AppendOnlyJournal<>(
                    "user_item_ledger",
                    new LedgerJournalSink(itemStoreConfig.routerFor("user_item_ledger")),
                    LedgerRow.CODEC, JOURNAL_CAPACITY, JOURNAL_BATCH, ledgerOutbox);

            itemSnapshotStore = snapshots;
            itemJournals = List.of(commandJournal, ledgerJournal);
            itemOutboxes = List.of(commandOutbox, ledgerOutbox);

            // 溢出转邮件的投递口：**每次写时解析** MailboxRuntime（邮箱扩展在本扩展之后才 init）。
            // 先绑一个引用会把「谁先初始化」变成隐性前置条件 —— 与离线发放、user.mail.deliver 同一做法。
            JournalItemCommandRecordStore commandStore = new JournalItemCommandRecordStore(
                    commandJournal, new JdbcItemCommandRecordStore(
                            itemStoreConfig.routerFor("user_item_command")));
            UserItemService itemService = new UserItemService(JsonlItemCatalog.INSTANCE, store,
                    new JournalItemAuditStore(ledgerJournal), commandStore,
                    () -> MailboxRuntime.service().map(mailbox -> mailbox::deliver));
            UserItemExchangeService exchangeService = new UserItemExchangeService(
                    JsonlItemCatalog.INSTANCE, itemService, commandStore);
            UserItemRuntime.install(itemService, exchangeService, store);
            // 结算入账（跨服回源）：记录口与积分账户同库同分片，服务本身无状态。
            SettlementRuntime.install(new SettlementService(
                    new JdbcSettlementRecordStore(itemStoreConfig.routerFor("user_settlement")),
                    SettlementService.USER_MARK_SCORES));
            // 刷库节奏：读运营参数 item.flushIntervalMs（未启用参数库 = 空快照 = 默认 1 秒）。
            // 每轮重新读快照，所以改值后最多等一次参数刷新（30 秒）或 reload_config 就生效。
            // 注册表是通用的（misc.writebehind）：以后邮件、统计等模块各自实现一个 FlushTarget 即可。
            //
            // 唯一注册点：本方法是注册周期任务的唯一地方，且注册前先拒绝「已经有了」——
            // 一份写缓存被两条周期任务驱动不会报错、不会写坏数据，只会让间隔参数失去意义、
            // 失败计数翻倍、监控出现两条曲线（详见 FlushRegistry 的 duplicateTickDetection）。
            if (flushRegistry != null) {
                throw new IllegalStateException("<ItemStoreExtension> write-behind 已经装配过："
                        + "重复装配会让同一份写缓存被两条周期任务驱动");
            }
            // 顺序：余额快照 → 命令记录 → 流水（命令记录早于余额会让重试少发）。
            flushRegistry = new FlushRegistry(new GameParamsFlushSource())
                    .register(new ItemFlushTarget(snapshots, commandJournal, ledgerJournal))
                    // 打开「第二个驱动者」自检：真实 tick 间隔明显小于节拍就 WARN。
                    .enableDuplicateTickDetection();
            FlushRuntime.install(flushRegistry);
            itemFlushJob = SchedulerManager.Schedulor.register(new JobContext(this::flushTick,
                    ScheduleType.WithFixedDelay, FLUSH_TICK_MS, FLUSH_TICK_MS,
                    TimeUnit.MILLISECONDS));
            // 看门狗：低频、只读状态。它存在的唯一理由是「刷库卡住时没人会喊」——
            // 而它不能是刷库任务自己（卡住的那个正是它）。
            flushWatchdogJob = SchedulerManager.Schedulor.register(new JobContext(this::flushWatchdog,
                    ScheduleType.WithFixedDelay, FLUSH_WATCHDOG_MS, FLUSH_WATCHDOG_MS,
                    TimeUnit.MILLISECONDS));
            EngineLogger.defaultLog.info("<ItemStoreExtension> write-behind 已启用：节拍 {}ms、"
                            + "模块 {}（刷库间隔是运营参数 <模块>.{}，可热改；"
                            + "GM 发放与游戏内写入走同一个节奏）",
                    FLUSH_TICK_MS, flushRegistry.names(), FlushRegistry.INTERVAL_KEY);
            replayFlushSpill();
        }
        UserItemRuntime.unavailableReason().ifPresentOrElse(
                reason -> EngineLogger.defaultLog.info(
                        "<ItemStoreExtension> 物品写服务不可用：{}", reason),
                () -> EngineLogger.defaultLog.info("<ItemStoreExtension> 物品写服务已装配"
                        + "（物品库 + 物品定义都在）"));
    }

    @Override
    public void destroy() {
        UserItemRuntime.uninstall();
        SettlementRuntime.uninstall();
        // 物品写路径：先停调度、带重试地排空，还不行就落盘兜底（见 drainFlushOnShutdown）。
        drainFlushOnShutdown();
        SnapshotStore<Long, ItemSnapshot> snapshots = itemSnapshotStore;
        itemSnapshotStore = null;
        if (snapshots != null && snapshots.pendingCount() > 0) {
            EngineLogger.defaultLog.warn("<ItemStoreExtension> 排空之后物品快照仍有 {} 个用户待落库"
                    + "（已由兜底文件覆盖；若落盘也失败，这些变更会丢）", snapshots.pendingCount());
        }
        List<AppendOnlyJournal<?>> journals = itemJournals;
        itemJournals = List.of();
        for (AppendOnlyJournal<?> journal : journals) {
            if (journal.pendingCount() > 0) {
                EngineLogger.defaultLog.warn("<ItemStoreExtension> 排空之后日志「{}」仍有 {} 条待落库"
                                + "（内存部分已由兜底文件覆盖；outbox 段保留在 {}）",
                        journal.table(), journal.pendingCount(),
                        itemOutboxDirectory().toAbsolutePath().normalize());
            }
        }
        List<Outbox<?>> outboxes = itemOutboxes;
        itemOutboxes = List.of();
        for (Outbox<?> outbox : outboxes) {
            try {
                outbox.close();
            } catch (RuntimeException e) {
                EngineLogger.defaultLog.warn("<ItemStoreExtension> 关闭物品 outbox 时出错（继续关闭）：{}",
                        e.getMessage(), e);
            }
        }
        // 关池时互调入站与邮箱都已由各自扩展（yaml 中排在后面、destroy 先执行）停掉，不会有新调用。
        ItemStoreConfig items = itemStoreConfig;
        itemStoreConfig = null;
        if (items != null) {
            try {
                items.close();
            } catch (RuntimeException e) {
                EngineLogger.defaultLog.warn("<ItemStoreExtension> 关闭物品库连接池时出错（继续关闭其它模块）：{}",
                        e.getMessage(), e);
            }
        }
    }

    /**
     * 调度节拍：让注册表判断各模块该不该刷。
     *
     * <p><b>异常只记日志，不能让调度线程死掉</b> —— 注册表内部已经按模块吞掉了刷库异常，
     * 这里兜的是「连判断都出错」这种不该发生的情况（例如参数来源实现有 bug）。
     */
    private void flushTick() {
        FlushRegistry registry = flushRegistry;
        if (registry == null) {
            return;
        }
        try {
            registry.tick();
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<ItemStoreExtension> write-behind 节拍出错（下一轮继续）：{}",
                    e.getMessage(), e);
        } finally {
            // 通知（含积压告警、失败、恢复）由这里统一打日志：公共层不绑定日志实现。
            FlushRuntime.logNotices();
        }
    }

    /**
     * 看门狗：只读状态。刷库这一轮卡住时喊一声（每分钟最多一条）。
     *
     * <p><b>为什么不在这里重试刷库</b>：重试会与卡住的那一轮并发（虽然写缓存有锁，但那等于
     * 让两条路径抢同一把锁、把问题藏起来）。这里只负责「让人知道」—— 处置是运维的事
     * （查库、或重启进程；数据在内存里，重启会丢，所以重启前先看兜底文件是否有内容）。
     */
    private void flushWatchdog() {
        FlushRegistry registry = flushRegistry;
        if (registry == null) {
            return;
        }
        registry.stalled().ifPresent(message -> {
            long now = System.currentTimeMillis();
            if (now - lastFlushStalledWarnMs < 60_000L) {
                return;
            }
            lastFlushStalledWarnMs = now;
            EngineLogger.defaultLog.error("<ItemStoreExtension> {}", message);
        });
        FlushRuntime.logNotices();
    }

    /**
     * 启动补写：上一次关服没刷进库、落盘兜底的内容。
     *
     * <p><b>为什么在装配之后立刻做</b>：这些条目属于玩家资产，越早回到库里越好；
     * 而且它们必须先于任何新写入进入缓存（否则新写入会与补写内容抢同一个 (用户, 物品) 的增量合并顺序，
     * 结果仍然正确，但排查时对不上）。
     *
     * <p><b>失败只记日志，不阻止启动</b>：兜底文件保留着，下次还能补 ——
     * 让进程起不来会把「数据没补上」升级成「服务不可用」。
     */
    private void replayFlushSpill() {
        FlushRegistry registry = flushRegistry;
        if (registry == null) {
            return;
        }
        try {
            FlushSpill.ReplayResult result = FlushSpill.replay(flushSpillFile(), registry);
            if (result.restored() == 0 && result.unknown().isEmpty() && result.failed().isEmpty()) {
                return;
            }
            if (result.deleted()) {
                EngineLogger.defaultLog.warn("<ItemStoreExtension> 已补写上轮关服未落库的 {} 条"
                        + "（兜底文件已删除）：{}", result.restored(), result.detail());
            } else {
                EngineLogger.defaultLog.error("<ItemStoreExtension> 关服兜底补写未完成"
                                + "（放回 {} 条，未知模块 {}，失败模块 {}）：{} —— 文件保留，"
                                + "库恢复后重启即可再补；处理完前不要手工删它",
                        result.restored(), result.unknown(), result.failed(), result.detail());
            }
        } catch (RuntimeException | java.io.IOException e) {
            EngineLogger.defaultLog.error("<ItemStoreExtension> 关服兜底文件读取失败（保留原文件）：{}",
                    e.getMessage(), e);
        }
    }

    /**
     * 运行时数据目录：与引擎的 port.txt / pid.txt 同处（{@code %TEMP%/mainserver-runtime}），
     * 不再落在工作目录下。
     *
     * <p>不叫「临时」而叫「运行时」：Java 的临时目录在系统重启或清理策略下会被删，
     * 里面的 outbox / 兜底文件只是<em>降级期间的缓冲</em>，正常关服会排空并删除；
     * 真要在掉电后保住它们，部署时应把 outbox 指到数据盘（见各自的系统属性）。
     */
    private static java.nio.file.Path runtimeDataDirectory() {
        return java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "mainserver-runtime");
    }

    /** 兜底文件：运行时目录下的固定名字（与「这个进程的那套库」绑定）。 */
    private static java.nio.file.Path flushSpillFile() {
        return runtimeDataDirectory().resolve("item-flush-spill.jsonl");
    }

    /**
     * outbox 目录：默认在运行时目录下的 {@code item-outbox}，可用 {@code -Dcom.zyd.game.itemOutboxDir}
     * 覆盖。
     *
     * <p><b>必须放在本地持久卷</b>：它是「库不可用时也不丢审计行」的最后一级缓冲；
     * 容器重建会丢它，NFS 上多节点共享 append 不可靠。
     */
    private static java.nio.file.Path itemOutboxDirectory() {
        String configured = System.getProperty("com.zyd.game.itemOutboxDir");
        return configured == null || configured.isBlank()
                ? runtimeDataDirectory().resolve("item-outbox")
                : java.nio.file.Path.of(configured.trim());
    }

    private static <T> Outbox<T> newItemOutbox(String name, JournalCodec<T> codec) {
        return new Outbox<>(itemOutboxDirectory().resolve(name), name, codec,
                OUTBOX_SEGMENT_BYTES, OUTBOX_MAX_BYTES);
    }

    /**
     * 关服排空：停调度 → 带重试地刷 → 还不行就落盘兜底。
     *
     * <p><b>为什么不是「刷一次、失败记个 WARN」</b>：写缓存里是玩家资产，关服时一次瞬时失败就丢一批；
     * 而重试的代价只是关服慢几百毫秒。预算用完仍失败才落盘 —— 落盘不要求库可用，只要求磁盘可写。
     */
    private void drainFlushOnShutdown() {
        Future<?> flushJob = itemFlushJob;
        itemFlushJob = null;
        if (flushJob != null) {
            flushJob.cancel(false);
        }
        Future<?> watchdogJob = flushWatchdogJob;
        flushWatchdogJob = null;
        if (watchdogJob != null) {
            watchdogJob.cancel(false);
        }
        FlushRegistry registry = flushRegistry;
        flushRegistry = null;
        FlushRuntime.uninstall();
        if (registry == null) {
            return;
        }
        FlushRegistry.DrainResult result = registry.drainOnShutdown(FLUSH_DRAIN_BUDGET_MS);
        if (result.clean()) {
            EngineLogger.defaultLog.info("<ItemStoreExtension> 关服排空完成：{} 轮，全部已落库",
                    result.attempts());
            return;
        }
        // 排空失败：先落盘，再报错。顺序不能反 —— 报错之后如果进程被运维立刻杀掉，就没机会落盘了。
        int spilled = 0;
        String spillError = "";
        try {
            spilled = FlushSpill.write(flushSpillFile(), registry);
        } catch (RuntimeException | java.io.IOException e) {
            spillError = "；落盘也失败：" + e.getMessage();
        }
        if (spilled > 0) {
            EngineLogger.defaultLog.error("<ItemStoreExtension> 关服排空失败（{} 轮后仍有 {} 条未落库：{}），"
                            + "已落盘 {} 条到 {}（下次启动自动补写）{}",
                    result.attempts(), result.remaining(), result.lastError(), spilled,
                    flushSpillFile().toAbsolutePath().normalize(), spillError);
        } else {
            EngineLogger.defaultLog.error("<ItemStoreExtension> 关服排空失败（{} 轮后仍有 {} 条未落库：{}），"
                            + "且落盘未成功 —— 这些变更会丢，请人工核对{}",
                    result.attempts(), result.remaining(), result.lastError(), spillError);
        }
    }
}
