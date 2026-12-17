package com.zyd.game.gameserver.config;

import com.zyd.game.gameserver.ResourceRoot;
import com.zyd.game.gameserver.db.DbNames;
import com.zyd.game.gameserver.db.config.ConnPoolSpec;
import com.zyd.game.gameserver.db.config.DbGroupSpec;
import com.zyd.game.gameserver.db.config.DbSpec;
import com.zyd.game.gameserver.db.config.ResourceDbConfigLoader;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.config.CommonConfigCache;
import com.zyd.game.misc.config.ConfigRowSource;
import com.zyd.game.misc.config.JdbcConfigRowSource;
import com.zyd.game.misc.config.PackageStateConfigCache;
import com.zyd.game.misc.config.ReloadScheduler;

import javax.sql.DataSource;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>真·游戏服配置缓存的组合根</b>：把 {@code misc.config} 的两个缓存与「本进程怎么连资源库」接起来，
 * 并给业务代码一个取用的地方。
 *
 * <h2>本类只管真·游戏服配置</h2>
 * 只有 {@code CommonConfig} / {@code PackageStateConfig} 这两张由既有迁移链维护、本工程只读的配置表。
 * 玩法配置（按版本下发的族）与运营参数（运维随时改的键）属于活动域，
 * 已移到 {@code com.zyd.game.gameserver.module.activity.config.ActivityConfigCaches} ——
 * 那边独立建连接、独立刷新、独立报状态。需要「一起刷 / 一起算指纹」的地方由组合根把两边拼起来，
 * 而不是让本类去认识活动模块。
 *
 * <h2>为什么要有这个类</h2>
 * {@code misc.config} 的边界是「不建偷偷连库的静态单例」—— 它只认 {@link ConfigRowSource} 与
 * {@link ReloadScheduler} 两个端口。于是「连哪个库、用谁的调度器、什么时候启动」这三件属于
 * <b>游戏服</b>的事必须落在游戏服，也就是这里。业务代码因此从 {@code CommonConfigCache.getInstance()}
 * 改成 {@link #common()}，而不再有任何一处自己 new 连接。
 *
 * <h2>为什么不用 {@code DbManager} 里已经建好的池</h2>
 * {@code Db} 只能发 SQL，没有 {@code DataSource} / {@code Connection} 访问器；而 {@code misc.config}
 * 的 {@link JdbcConfigRowSource} 要的就是 {@link DataSource}。复用 {@code Db} 需要在
 * {@code misc.config} 里加一层适配，代价比多读一次配置大 —— 所以这里按配置树自己建一个
 * 最简 {@link DataSource}（只用于启动期与周期刷新）。
 *
 * <h2>连接代价</h2>
 * {@link DriverManagerDataSource} 不做池化，每次 {@code getConnection} 都新建连接。
 * 本类只在<b>刷新</b>时用连接（默认 30 秒一次、每次 2 条），所以代价是「每 30 秒 2 条短连接」。
 * <b>不要把这里当池用</b>：接到每条消息都要查库的路径上会看到数据库连接数随 QPS 上涨。
 *
 * <h2>口令</h2>
 * {@code ConnPoolInfo.password} 是外部 loader <b>已解密</b>的明文，只交给
 * {@link DriverManagerDataSource}（它的 {@code toString()} 打码）。本类与日志里<b>不出现</b>口令、
 * 也不打印完整连接串（只打库组名与条数）。
 *
 * <h2>初始化顺序</h2>
 * 必须在 {@code DbConfigInitial}（资源库可用）与 {@code SchedulerManager}（调度器已 start）之后调用
 * —— 见 {@link ConfigInitialManager} 的有序列表。初始化在启动线程上同步完成：两个缓存都
 * <b>先 reload 再调度</b>，所以 {@link #common()} 一旦能返回对象，快照里就已经是真实数据（不是空表）。
 *
 * <h2>并发</h2>
 * {@code instance} 是 {@code volatile}；{@link #initial} / {@link #destroy} 由启动/关闭线程成对调用，
 * 本类内部用类锁串行化这两个方法（生命周期操作，不是热路径）。读路径 {@link #common()} /
 * {@link #packageState()} 不加锁。
 *
 * <h2>失败语义</h2>
 * 任一缓存 reload 失败都会向上抛（不降级成「半可用」），并且已经启动的那一个会被停掉 ——
 * 否则调度器上会留一条每 30 秒失败一次的周期任务，关服时还会因为「缓存没初始化」再报一次错，
 * 把真正的原因盖掉。
 */
public final class ConfigCaches {

    /** 配置表所在的库组（与外部实现一致：{@code DbNames.RESOURCE}）。 */
    private static final String RESOURCE_DB_GROUP = DbNames.RESOURCE;

    /** 互斥 {@link #initial} 与 {@link #destroy}，避免重复初始化与关服竞态。 */
    private static final ReentrantLock LIFECYCLE_LOCK = new ReentrantLock();

    private static volatile ConfigCaches instance;

    private final CommonConfigCache common;

    private final PackageStateConfigCache packageState;

    /** 状态上报任务的句柄（失败计数变化时打一条 WARN，并推一条指标）。 */
    private volatile ReloadScheduler.Handle statusHandle;

    /**
     * 失败计数 → 指标出口的接线（只在调度线程访问，见其类注释的并发说明）。
     *
     * <p>它自己记住「上一次推过的数」，所以这里不再另存 {@code lastReported*}。
     */
    private final ReloadFailureReporter failureReporter = new ReloadFailureReporter();

    private ConfigCaches(CommonConfigCache common, PackageStateConfigCache packageState) {
        this.common = common;
        this.packageState = packageState;
    }

    /**
     * 建连接 → 建两个缓存 → 各自 reload 一次并挂上周期刷新。
     *
     * <p>调用方是 {@link ConfigCacheInitial}（配置链的一步，顺序见 {@code ConfigInitialManager} 的构造器）。
     * 重复调用会抛 —— 与引擎「同一进程只能启动一次」同一条判据：第二次调用意味着有人绕过了生命周期。
     *
     * @param scheduler     周期刷新用的调度端口（游戏服传 {@code SchedulerManager.Schedulor} 的适配器）
     * @param periodSeconds 刷新周期（秒），外部实现用 30
     */
    static void initial(ReloadScheduler scheduler, long periodSeconds) {
        LIFECYCLE_LOCK.lock();
        try {
            if (instance != null) {
                throw new IllegalStateException("<ConfigCaches> 已经初始化过：配置缓存是进程级单例，"
                        + "重复初始化说明有人绕过了 ConfigInitialManager 的生命周期");
            }
            ConfigRowSource rowSource = new JdbcConfigRowSource(new Jdbc(createResourceDataSource()));
            CommonConfigCache common = new CommonConfigCache(rowSource);
            PackageStateConfigCache packageState = new PackageStateConfigCache(rowSource);
            try {
                common.startReloadScheduler(scheduler, periodSeconds);
                packageState.startReloadScheduler(scheduler, periodSeconds);
            } catch (RuntimeException e) {
                // 已经起来的那个必须停掉：否则关服时它会因为「另一个没起来」再报一次，
                // 而且调度器上会留一条永远失败的周期任务。
                stopQuietly(common, packageState);
                throw e;
            }

            instance = new ConfigCaches(common, packageState);
            instance.startStatusReporter(scheduler, periodSeconds);
            MainLogger.defaultLog.info("<ConfigCaches> 配置缓存已就绪：commonConfigKeys={}, packageStateRows={},"
                            + " periodSeconds={}",
                    common.getKeys().size(), packageState.getAllPackStateConfigMap().size(), periodSeconds);
        } finally {
            LIFECYCLE_LOCK.unlock();
        }
    }

    /**
     * 停周期刷新。<b>幂等</b>；未初始化时是空操作。
     *
     * <p>先停包状态再停公共配置（与启动逆序）。停止只取消调度，<b>不清空快照、也不清掉持有者</b> ——
     * 关服排空阶段仍在跑的请求还能读到最后一版配置，不会因为「关服中」变成
     * {@link IllegalStateException}。这是有意的取舍：配置是只读数据，关服时读到旧值无害，
     * 而「排空途中读配置失败」会让最后一批用户存档路径失败（那才是不可接受的）。
     *
     * <p>代价：{@code destroy} 之后 {@link #common()} 仍返回同一个对象。因为引擎保证
     * 同一进程只启动一次，不存在「销毁后再初始化」的合法用法，所以不做区分。
     */
    static void destroy() {
        LIFECYCLE_LOCK.lock();
        try {
            ConfigCaches current = instance;
            if (current == null) {
                return;
            }
            // 先停状态上报：否则关服后它还会往日志里写一条「失败计数变化」，
            // 而那时缓存正在被拆，读数没有意义。
            ReloadScheduler.Handle handle = current.statusHandle;
            if (handle != null) {
                try {
                    handle.cancel();
                } finally {
                    current.statusHandle = null;
                }
            }
            current.packageState.stopReloadScheduler();
            current.common.stopReloadScheduler();
        } finally {
            LIFECYCLE_LOCK.unlock();
        }
    }

    /**
     * 公共配置（{@code CommonConfig} 表）。
     *
     * @throws IllegalStateException 还没初始化（通常是静态初始化里读配置，或单测没跑配置链）
     */
    public static CommonConfigCache common() {
        return requireInstance().common;
    }

    /**
     * 包状态配置（{@code PackageStateConfig} 表）。
     *
     * @throws IllegalStateException 还没初始化
     */
    public static PackageStateConfigCache packageState() {
        return requireInstance().packageState;
    }

    private static ConfigCaches requireInstance() {
        ConfigCaches current = instance;
        if (current == null) {
            throw new IllegalStateException("<ConfigCaches> 配置缓存尚未初始化：先让 InfrastructureBootstrap.init() "
                    + "跑到 ConfigCacheInitial（配置链里排在 SchedulerManager 之后的一步）；不要在静态初始化里读配置");
        }
        return current;
    }

    /**
     * 两个缓存各自的一行状态（GM {@code print_info} 用）。
     *
     * <p>未初始化时返回 {@code notInitialized} 而不是抛：{@code print_info} 是运维在故障时
     * 最先敲的命令，配置链没起来时它也必须能回包（否则排查时连「哪一步没起来」都看不到）。
     */
    public static String reloadStatus() {
        ConfigCaches current = instance;
        if (current == null) {
            return "notInitialized";
        }
        return "common[" + current.common.status() + "] packageState[" + current.packageState.status() + "]";
    }

    /**
     * 两个配置缓存的累计刷新轮数（Prometheus 桥接用）。
     *
     * <p>未初始化时返回 {@code 0} 而不是抛：指标抓取可能发生在配置链起来之前的启动窗口，
     * 那时 {@code /metrics} 仍应能返回 JVM 与引擎指标。轮数只增不减；配了周期刷新后
     * 长时间不增长说明调度任务停了（对应 {@code dependency-exit.md} §6.5 的可观测性判据）。
     */
    public static long reloadRounds(String cache) {
        ConfigCaches current = instance;
        if (current == null) {
            return 0L;
        }
        if ("common".equals(cache)) {
            return current.common.getReloadCount();
        }
        if ("packageState".equals(cache)) {
            return current.packageState.getReloadCount();
        }
        throw new IllegalArgumentException("未知配置缓存名：" + cache);
    }

    /**
     * 两个配置缓存的累计刷新失败数（Prometheus 桥接用）；未初始化时返回 {@code 0}。
     * 与 {@link ReloadFailureReporter} 推给 {@code EngineCounterSink} 的增量不同，
     * 这里直接暴露缓存自己的累计值，服务重启后归零。
     */
    public static long reloadFailures(String cache) {
        ConfigCaches current = instance;
        if (current == null) {
            return 0L;
        }
        if ("common".equals(cache)) {
            return current.common.getReloadFailureCount();
        }
        if ("packageState".equals(cache)) {
            return current.packageState.getReloadFailureCount();
        }
        throw new IllegalArgumentException("未知配置缓存名：" + cache);
    }

    /**
     * 本进程真·游戏服配置的指纹段（{@code common=… packageState=…}）。
     *
     * <p><b>为什么只出这一段</b>：玩法配置那一段由活动模块的
     * {@code ActivityConfigCaches#fingerprint()} 给出，{@code PeerExtension} 把两段拼成完整指纹。
     * 这样「配置指纹」的定义仍只有 {@link ConfigFingerprint} 一处，
     * 而公共配置包不必认识玩法配置。
     *
     * <p><b>未初始化时返回 {@link ConfigFingerprint#NOT_INITIALIZED} 而不是抛</b>：广播的入站处理器
     * 可能在任何时刻被调到（包括配置链还没起来的启动窗口）。抛出去会变成一条对端的 {@code FAILED}，
     * 而这里真正的事实是「本进程还没有配置可比」。
     */
    public static String fingerprint() {
        ConfigCaches current = instance;
        if (current == null) {
            return ConfigFingerprint.NOT_INITIALIZED;
        }
        return ConfigFingerprint.ofConfig(current.common.snapshot(), current.packageState.getAllPackStateConfigMap());
    }

    /**
     * 起一个与刷新同周期的状态上报任务：<b>失败计数变化时打一条 WARN，并把增量推给指标出口</b>。
     *
     * <p><b>为什么需要它</b>：{@code print_info} 只有 GM 主动敲才看得到；周期刷新在后台失败时，
     * 若没人敲命令就<b>没有任何日志</b> —— 这正是 v1「跑没跑看不出来」的另一个版本。
     * 这里只在计数<b>变化</b>时打（不是每 30 秒一条），所以不会把日志刷满。
     *
     * <p><b>为什么还要推指标</b>：WARN 是日志，翻不出「累计失败多少次」，也接不进采集端。
     * 推给 {@link ReloadFailureReporter} 之后，{@code print_info} 的 {@code counters.*} 行里
     * 会多出 {@code ConfigReload|common|failures} 与 {@code ConfigReload|packageState|failures} ——
     * 日志（有人看时）与读数（可被采集）两条路都有，而不是二选一。
     *
     * <p><b>为什么放在 mainserver 而不是 misc</b>：{@code misc} 没有日志依赖（公共层不绑定日志实现），
     * 计数由它提供、告警由组合根决定 —— 这是两件事。
     */
    private void startStatusReporter(ReloadScheduler scheduler, long periodSeconds) {
        this.statusHandle = scheduler.scheduleWithFixedDelay(this::reportReloadFailures, periodSeconds);
    }

    private void reportReloadFailures() {
        long commonFailures = common.getReloadFailureCount();
        long packageStateFailures = packageState.getReloadFailureCount();
        long change = failureReporter.report(commonFailures, packageStateFailures);
        if (change == 0) {
            return;
        }
        long failures = commonFailures + packageStateFailures;
        if (change > 0) {
            MainLogger.defaultLog.warn("<ConfigCaches> 配置刷新失败累计 {} 次（较上次 +{}）：{}",
                    failures, change, reloadStatus());
        } else {
            // 计数不会自己下降；出现说明有人重新建了缓存（或重置），留一条线索。
            MainLogger.defaultLog.info("<ConfigCaches> 配置刷新失败计数被重置：now={} last={}",
                    failures, failures - change);
        }
    }

    /**
     * 手动刷新两个配置缓存（GM {@code reload_config} 用）。
     *
     * <p><b>两个都尝试</b>：一个失败不代表另一个也坏（两张表在同一库组，但失败可能是单表问题）。
     * 失败时抛 {@link IllegalStateException}，消息里带「哪一张失败 + 原因 + 两个缓存的状态」——
     * GM 回包里能直接看到，不用去翻日志。
     *
     * <p><b>只刷这两张表</b>：玩法配置由活动模块的 {@code ActivityConfigCaches#reloadNow()} 负责，
     * 组合根（{@code AdminHandler_ReloadConfig}）把两边的摘要拼在一起回给 GM。
     *
     * @return 成功时的摘要：{@code commonKeys=N packageStateRows=M status=...}
     * @throws IllegalStateException 尚未初始化，或任一缓存刷新失败
     */
    public static String reloadNow() {
        ConfigCaches current = requireInstance();
        int commonKeys = -1;
        RuntimeException commonFailure = null;
        try {
            commonKeys = current.common.reload();
        } catch (RuntimeException e) {
            commonFailure = e;
        }
        int packageRows = -1;
        RuntimeException packageFailure = null;
        try {
            packageRows = current.packageState.reload();
        } catch (RuntimeException e) {
            packageFailure = e;
        }
        String summary = "commonKeys=" + commonKeys + " packageStateRows=" + packageRows
                + " status=" + reloadStatus();
        if (commonFailure != null || packageFailure != null) {
            throw new IllegalStateException("<ConfigCaches> 手动刷新失败：" + summary
                    + (commonFailure == null ? "" : " commonFailure=" + commonFailure)
                    + (packageFailure == null ? "" : " packageStateFailure=" + packageFailure),
                    commonFailure != null ? commonFailure : packageFailure);
        }
        return summary;
    }

    private static void stopQuietly(CommonConfigCache common, PackageStateConfigCache packageState) {
        try {
            packageState.stopReloadScheduler();
        } catch (RuntimeException e) {
            MainLogger.defaultLog.warn("<ConfigCaches> 初始化失败后停包状态配置刷新出错", e);
        }
        try {
            common.stopReloadScheduler();
        } catch (RuntimeException e) {
            MainLogger.defaultLog.warn("<ConfigCaches> 初始化失败后停公共配置刷新出错", e);
        }
    }

    /**
     * 从资源库配置里取出 {@code resource} 库组的<b>主库</b>连接信息，建一个最简 {@link DataSource}。
     *
     * <p><b>为什么自己再读一次配置树</b>：{@code DbManager} 已经按同一份配置建了池，
     * 但它对外只暴露 {@code Db}（只能发 SQL），拿不到 {@code DataSource}；而
     * {@code misc.config} 的 {@link JdbcConfigRowSource} 要的是 {@link DataSource}。
     * 复用 {@code Db} 需要在 {@code misc.config} 里加一层适配，代价比多读一次配置大。
     * 本方法只在<b>启动期</b>调一次（不是每次刷新都读）。
     *
     * <p><b>取第一个连接池</b>：{@code connPools().get(0)} 是主库 —— 外部 {@code MasterSlaveConnPool}
     * 里 {@code DbOps.hasWriteOp(ops)} 为真时也是直接用 {@code connPools[0]}（用 {@code javap}
     * 与源码实测），即第 0 个就是主库，其余才是从库。配置是读操作但<b>必须读主库</b> ——
     * 从库有复制延迟，读到旧配置的表现是「改了配置过一会儿才生效」，而那种现象会被归因到缓存刷新周期上。
     */
    private static DataSource createResourceDataSource() {
        List<DbGroupSpec> groups = ResourceDbConfigLoader.load(ResourceRoot.jdbc(), ResourceRoot.appScopes());
        if (groups.isEmpty()) {
            throw new IllegalStateException("<ConfigCaches> 资源库里没有读到任何库组定义（availableDbGroups 为空？）");
        }
        for (DbGroupSpec group : groups) {
            if (!RESOURCE_DB_GROUP.equals(group.groupName())) {
                continue;
            }
            if (group.dbs().isEmpty()) {
                throw new IllegalStateException("<ConfigCaches> 库组「" + RESOURCE_DB_GROUP
                        + "」没有库定义：检查资源库里的 LogicDbSource / PhysicalDbSource 是否配对");
            }
            DbSpec masterDb = firstDbWithPool(group.dbs());
            if (masterDb == null) {
                throw new IllegalStateException("<ConfigCaches> 库组「" + RESOURCE_DB_GROUP
                        + "」的连接池列表为空：检查 PhysicalDbSource 里是否登记了该库的物理地址");
            }
            ConnPoolSpec master = masterDb.connPools().get(0);
            if (master.url() == null || master.user() == null || master.password() == null) {
                // 只说缺哪个字段，不回显值 —— 这里可能就是口令。
                throw new IllegalStateException("<ConfigCaches> 库组「" + RESOURCE_DB_GROUP
                        + "」的连接信息不完整（url/user/password 有一项为 null）");
            }
            return new DriverManagerDataSource(master.url(), master.user(), master.password(), masterDb.realName());
        }
        throw new IllegalStateException("<ConfigCaches> 资源库配置里没有库组「" + RESOURCE_DB_GROUP
                + "」：它必须出现在 availableDbGroups 里（配置表就放在这个库组）");
    }

    /**
     * 找第一个「有连接池配置」的库定义。
     *
     * <p>返回 {@link DbSpec} 而不是 {@link ConnPoolSpec}：<b>库名也要一起带出去</b> ——
     * 库组里登记的连接串常常不带库名（库名在 {@code PhysicalDbSource.realName} 里），
     * 少了它 MySQL 会回 {@code errorCode=1046 No database selected}
     * （2026-11-13 实测：{@code SELECT Name, Value FROM CommonConfig} 直接失败）。
     * 外部的 {@code ConnPoolDb#getConnection(int)} 也是把 {@code realName} 交给
     * {@code Connection#setCatalog}，这里对齐同一语义。
     */
    private static DbSpec firstDbWithPool(List<DbSpec> dbSpecs) {
        for (DbSpec dbSpec : dbSpecs) {
            if (!dbSpec.connPools().isEmpty()) {
                return dbSpec;
            }
        }
        return null;
    }
}