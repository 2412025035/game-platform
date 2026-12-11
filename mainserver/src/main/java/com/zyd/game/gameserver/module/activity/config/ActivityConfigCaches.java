package com.zyd.game.gameserver.module.activity.config;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

import com.zyd.game.gameserver.config.ConfigFingerprint;
import com.zyd.game.gameserver.log.EnvLogLevelBridge;
import com.zyd.game.gameserver.log.Log4jLevelSetter;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.appconfig.AppConfigEntry;
import com.zyd.game.misc.appconfig.JdbcAppConfigStore;
import com.zyd.game.misc.config.ReloadScheduler;
import com.zyd.game.misc.gameplayconfig.GameplayConfigVersion;
import com.zyd.game.misc.gameplayconfig.JdbcGameplayConfigStore;

/**
 * <b>活动模块配置缓存的组合根</b>：玩法配置版本 + 运营参数快照，各自的周期刷新与状态上报。
 *
 * <h2>为什么它不在 {@code config} 包里</h2>
 * 这两类配置都是<b>玩法/活动数据</b>（玩法配置按版本下发给客户端、运营参数是运维随时改的键），
 * 不是「游戏服基础配置」（{@code CommonConfig} / {@code PackageStateConfig}）。
 * 把它们留在 {@code config} 会让公共配置包认识玩法 —— 所以搬到活动模块，各自持有自己的缓存。
 * {@code config} 只剩真·游戏服配置与通用的 JSONL 读取机制。
 *
 * <h2>与 {@code ConfigCaches} 的分工</h2>
 * 两者是<b>同一个库（{@code platform_config}）的两个用途</b>，但启用与否互不影响：
 * 只关心其中一个的部署不该被迫配另一个。所以这里<b>独立</b>建连接、独立刷新、独立报状态。
 * 跨模块的「一起刷」「一起算指纹」由组合根（{@code AdminHandler_ReloadConfig} /
 * {@code EngineRuntimeExtension}）把两边拼起来，而不是让任意一方去认识另一方。
 *
 * <h2>失败语义</h2>
 * 刷新失败<b>不换快照</b>（保留上一版继续服务），失败计数与最近原因留在各自的缓存里；
 * 周期任务的异常在这里吞掉并打 WARN —— 抛给调度器会把这条任务从调度表里摘掉，
 * 表现是「刷了几轮之后再也不刷了」，而日志里只有一条异常。
 *
 * <p><b>并发</b>：{@code instance} 是 {@code volatile}；{@link #initial} / {@link #destroy}
 * 由启动/关闭线程成对调用，用类锁串行化这两个方法（生命周期操作，不是热路径）。
 * 读路径 {@link #gameplayConfig()} / {@link #params()} 不加锁。
 */
public final class ActivityConfigCaches {

    /** 互斥 {@link #initial} 与 {@link #destroy}，避免重复初始化与关服竞态。 */
    private static final ReentrantLock LIFECYCLE_LOCK = new ReentrantLock();

    private static volatile ActivityConfigCaches instance;

    /** 玩法配置版本缓存；{@code null} = 没配 {@code platform_config} 的库（默认不启用）。 */
    private final GameplayConfigCache gameplayConfig;

    /** 运营参数快照缓存；{@code null} = 没配 {@link GameParamDb#CONFIG_PATH_PROPERTY}（默认不启用）。 */
    private final GameParamCache params;

    /** 玩法配置的周期刷新句柄；{@code null} = 未启用。 */
    private volatile ReloadScheduler.Handle gameplayConfigHandle;

    /** 运营参数的周期刷新句柄；{@code null} = 未启用。 */
    private volatile ReloadScheduler.Handle paramsHandle;

    private ActivityConfigCaches(GameplayConfigCache gameplayConfig, GameParamCache params) {
        this.gameplayConfig = gameplayConfig;
        this.params = params;
    }

    /**
     * 按配置建缓存 → 各自 reload 一次 → 挂上周期刷新。
     *
     * <p>调用方是 {@link ActivityConfigInitial}（配置链的一步，排在 {@code ConfigCacheInitial} 之后 ——
     * 两者都只依赖调度器已启动）。重复调用会抛，与引擎「同一进程只能启动一次」同一条判据。
     *
     * @param scheduler     周期刷新用的调度端口（游戏服传 {@code SchedulerManager.Schedulor} 的适配器）
     * @param periodSeconds 刷新周期（秒），外部实现用 30
     */
    public static void initial(ReloadScheduler scheduler, long periodSeconds) {
        LIFECYCLE_LOCK.lock();
        try {
            if (instance != null) {
                throw new IllegalStateException("<ActivityConfigCaches> 已经初始化过：活动配置缓存是进程级单例，"
                        + "重复初始化说明有人绕过了 ConfigInitialManager 的生命周期");
            }
            GameplayConfigCache gameplayConfig = createGameplayConfigCache();
            GameParamCache params = createGameParamCache();
            // 先 reload 再调度：一旦能取到对象，快照里就已经是真实数据（不是空表）。
            if (gameplayConfig != null) {
                gameplayConfig.reload();
            }
            if (params != null) {
                params.reload();
            }
            instance = new ActivityConfigCaches(gameplayConfig, params);
            if (gameplayConfig != null) {
                instance.startGameplayConfigReloader(scheduler, periodSeconds);
            }
            if (params != null) {
                instance.startParamsReloader(scheduler, periodSeconds);
            }
            MainLogger.defaultLog.info("<ActivityConfigCaches> 活动配置缓存已就绪：gameplayFamilies={}, params={},"
                            + " periodSeconds={}",
                    gameplayConfig == null ? "disabled" : gameplayConfig.versions().size(),
                    params == null ? "disabled" : params.snapshot().size(), periodSeconds);
        } finally {
            LIFECYCLE_LOCK.unlock();
        }
    }

    /**
     * 按配置建玩法配置缓存；<b>没配库就返回 {@code null}（功能不启用）</b>。
     *
     * <p>键名写错、文件读不了都会在 {@link GameplayConfigDb#loadConfigured()} 里抛 ——
     * 「配了就必须生效」，静默退回「不启用」会让运维以为玩法配置在热更、实际从来没读过。
     */
    private static GameplayConfigCache createGameplayConfigCache() {
        return GameplayConfigDb.loadConfigured()
                .map(db -> new GameplayConfigCache(new JdbcGameplayConfigStore(new Jdbc(db.dataSource()))))
                .orElse(null);
    }

    /**
     * 按配置建运营参数缓存；<b>没配库就返回 {@code null}（功能不启用）</b>。
     *
     * <p>与玩法配置各配一份：两者在同一个库，但用途与失效判据完全不同
     * （版本号 vs 到期时刻 / 版本行），启用与否也互不相干。
     *
     * <p><b>2026-12-10：读的那张表换成了 {@code app_config}（只取 {@code Scope=BIZ}）。</b>
     * 理由与边界见 {@code game-platform/docs/config-strategy.md} §9.3：旧的两层
     * {@code override ?? base} 已定退出，「谁改的」直接写在行上，读侧只剩一条 SELECT。
     * 连接配置没有变（同一个 {@code platform_config} 库，仍由 {@link GameParamDb} 给），
     * 所以升级不需要加新的 {@code -D}；但<b>旧表的数据要先迁到 {@code app_config}</b>
     * （迁移脚本在 {@code db/history/2026-12-10/}），否则这里会读到一份空快照 ——
     * 表现是「所有键都回默认值」，而日志里只有一行 `keys=0`。
     *
     * <p><b>ENV 的热更桥</b>（2026-12-11）：{@code ENV/<logger>.log.level} 不是 BIZ 快照的一部分，
     * 但同一张表里就有。这里把「读全表 → 交给桥」接成加载后的回调：启动首读时值非法就抛
     * （{@code failFast}），之后周期刷新只记 WARN 并保留当前级别。
     */
    private static GameParamCache createGameParamCache() {
        return GameParamDb.loadConfigured()
                .map(db -> {
                    JdbcAppConfigStore appConfig =
                            new JdbcAppConfigStore(new Jdbc(db.dataSource()), db.env());
                    AppConfigParamStore store = new AppConfigParamStore(appConfig);
                    EnvLogLevelBridge bridge = new EnvLogLevelBridge(Log4jLevelSetter.INSTANCE);
                    // 版本号交给缓存自己按需读：周期刷新因此只读一行（见 GameParamCache 的说明）。
                    return new GameParamCache(store, db.env(), store::version,
                            () -> applyEnvLogLevels(bridge, appConfig));
                })
                .orElse(null);
    }

    /**
     * 读全表、只取 ENV 的日志级别行，交给桥；跳过项逐条打 WARN。
     *
     * <p>{@code failFast=false}：启动首读之后每 30 秒都会再进这里。非法值抛出去会被周期任务
     * 的 catch 吞掉并变成「整轮参数刷新失败」，而实际只坏了一个日志级别键 ——
     * 保留当前级别、记一条 WARN 更准确。
     */
    private static void applyEnvLogLevels(EnvLogLevelBridge bridge, JdbcAppConfigStore appConfig) {
        EnvLogLevelBridge.Result result =
                bridge.apply(appConfig.all(AppConfigEntry.Scope.ENV), false);
        for (String message : result.messages()) {
            MainLogger.defaultLog.warn("<ActivityConfigCaches> ENV 日志级别未生效：{}", message);
        }
    }

    /**
     * 给运营参数挂周期刷新（与玩法配置同周期）。
     *
     * <p><b>走 {@link GameParamCache#reloadIfChanged()}</b>：每 30 秒只读一行版本号，
     * 版本没变就不拉全表（见那个方法的说明）。启动时的首读与 GM 一键发布仍走 {@code reload()}。
     *
     * <p><b>失败要吞掉</b>：周期任务的异常若抛给调度器，会把这条任务从调度表里摘掉 ——
     * 表现是「刷了几轮之后再也不刷了」，而日志里只有一条异常。
     */
    private void startParamsReloader(ReloadScheduler scheduler, long periodSeconds) {
        this.paramsHandle = scheduler.scheduleWithFixedDelay(() -> {
            try {
                params.reloadIfChanged();
            } catch (RuntimeException e) {
                MainLogger.defaultLog.warn("<ActivityConfigCaches> 运营参数刷新失败（保留上一版快照）：{}", e.getMessage());
            }
        }, periodSeconds);
    }

    /** 给玩法配置挂周期刷新（与运营参数同周期）。失败处置同 {@link #startParamsReloader}。 */
    private void startGameplayConfigReloader(ReloadScheduler scheduler, long periodSeconds) {
        this.gameplayConfigHandle = scheduler.scheduleWithFixedDelay(() -> {
            try {
                gameplayConfig.reload();
            } catch (RuntimeException e) {
                MainLogger.defaultLog.warn("<ActivityConfigCaches> 玩法配置版本刷新失败（保留上一版快照）：{}", e.getMessage());
            }
        }, periodSeconds);
    }

    /**
     * 停周期刷新。<b>幂等</b>；未初始化时是空操作。
     *
     * <p>只取消调度，<b>不清空快照</b> —— 关服排空阶段仍在跑的请求还能读到最后一版配置。
     */
    public static void destroy() {
        LIFECYCLE_LOCK.lock();
        try {
            ActivityConfigCaches current = instance;
            if (current == null) {
                return;
            }
            ReloadScheduler.Handle gameplayHandle = current.gameplayConfigHandle;
            if (gameplayHandle != null) {
                try {
                    gameplayHandle.cancel();
                } finally {
                    current.gameplayConfigHandle = null;
                }
            }
            ReloadScheduler.Handle paramsReloadHandle = current.paramsHandle;
            if (paramsReloadHandle != null) {
                try {
                    paramsReloadHandle.cancel();
                } finally {
                    current.paramsHandle = null;
                }
            }
        } finally {
            LIFECYCLE_LOCK.unlock();
        }
    }

    /**
     * 玩法配置版本缓存。
     *
     * @return 未启用（没配 {@link GameplayConfigDb#CONFIG_PATH_PROPERTY}）时为空
     * @throws IllegalStateException 配置链还没起来（与 {@code ConfigCaches#common()} 一致）
     */
    public static Optional<GameplayConfigCache> gameplayConfig() {
        return Optional.ofNullable(requireInstance().gameplayConfig);
    }

    /**
     * 运营参数缓存。
     *
     * @return 未启用（没配 {@link GameParamDb#CONFIG_PATH_PROPERTY}）时为空 ——
     *         调用方据此走「没有这个参数」的默认行为，而不是读到一份空快照再猜
     * @throws IllegalStateException 配置链还没起来
     */
    public static Optional<GameParamCache> params() {
        return Optional.ofNullable(requireInstance().params);
    }

    /**
     * 运营参数缓存，<b>不抛</b>：未初始化或未启用都返回空。
     *
     * <p><b>为什么需要这个变体</b>：消费方可能在<b>周期任务</b>里读参数（例如物品写缓存的刷库间隔）。
     * 那种路径上抛异常会让这一轮工作被跳过 —— 对刷库来说就是「条目留在缓存里不落库」。
     */
    public static Optional<GameParamCache> paramsOrEmpty() {
        ActivityConfigCaches current = instance;
        return current == null ? Optional.empty() : Optional.ofNullable(current.params);
    }

    /**
     * 活动配置的一段状态（GM {@code print_info} 用）。
     *
     * <p>未初始化时返回 {@code notInitialized} 而不是抛：{@code print_info} 是运维在故障时
     * 最先敲的命令，配置链没起来时它也必须能回包。
     */
    public static String reloadStatus() {
        ActivityConfigCaches current = instance;
        if (current == null) {
            return "notInitialized";
        }
        return "gameplayConfig[" + (current.gameplayConfig == null ? "disabled" : current.gameplayConfig.status())
                + "] params[" + (current.params == null ? "disabled" : current.params.status()) + "]";
    }

    /**
     * 手动刷新玩法配置版本缓存（GM {@code reload_config} 用）。
     *
     * <p><b>只刷玩法配置，不刷运营参数</b>：这与重构前的行为一致 —— {@code reload_config} 刷的是
     * 配置表与玩法版本，运营参数按自己的周期刷新（{@code item.flushIntervalMs} 这类键改完最多等一次
     * 参数刷新）。要改这条语义请先确认依赖它的排障口径。
     * 需要「立刻刷参数」时走 {@link #reloadParamsNow()}（GM 的参数一键发布用它，不改变本方法语义）。
     *
     * @return 成功时的摘要：{@code gameplayFamilies=N status=...}
     * @throws IllegalStateException 尚未初始化，或玩法配置刷新失败
     */
    public static String reloadNow() {
        ActivityConfigCaches current = requireInstance();
        String gameplayFamilies = "disabled";
        RuntimeException gameplayFailure = null;
        if (current.gameplayConfig != null) {
            try {
                gameplayFamilies = String.valueOf(current.gameplayConfig.reload());
            } catch (RuntimeException e) {
                gameplayFailure = e;
            }
        }
        String summary = "gameplayFamilies=" + gameplayFamilies + " status=" + reloadStatus();
        if (gameplayFailure != null) {
            throw new IllegalStateException("<ActivityConfigCaches> 手动刷新失败：" + summary
                    + " gameplayConfigFailure=" + gameplayFailure, gameplayFailure);
        }
        return summary;
    }

    /**
     * 手动刷新运营参数缓存（{@code reload.config} 带 {@code params=true} 时调用）。
     *
     * <p><b>为什么单独一个方法而不是并进 {@link #reloadNow()}</b>：{@code reload_config} 的语义
     * 是「刷配置表与玩法版本」，而运营参数按自己的周期刷新 —— 这是刻意保留的（见 {@link #reloadNow()}）。
     * GM 的「参数一键发布」需要的是「只刷参数、立刻生效」，所以给它一条独立的入口，
     * 而不是改变 {@code reload_config} 的含义。
     *
     * @return 成功时的摘要：{@code params keys=N status=...}
     * @throws IllegalStateException 尚未初始化，或运营参数库未配置（此时调用方应回「不支持」），
     *                               或刷新失败（快照保持上一版，失败计数已记录）
     */
    public static String reloadParamsNow() {
        ActivityConfigCaches current = requireInstance();
        GameParamCache params = current.params;
        if (params == null) {
            throw new IllegalStateException("<ActivityConfigCaches> 本进程没有配置运营参数库"
                    + "（" + GameParamDb.CONFIG_PATH_PROPERTY + " 未设置），不能刷新参数");
        }
        int keys = params.reload();
        return "params keys=" + keys + " status=" + params.status();
    }

    /**
     * 玩法配置那一段指纹（{@code gameplay=…}），供组合根与真配置两段拼成完整指纹。
     *
     * <p>未初始化时返回 {@link ConfigFingerprint#NOT_INITIALIZED}：广播的入站处理器可能在任何时刻
     * 被调到（包括配置链还没起来的启动窗口），那时「本进程还没有配置可比」是唯一正确的回答。
     */
    public static String fingerprint() {
        ActivityConfigCaches current = instance;
        if (current == null) {
            return ConfigFingerprint.NOT_INITIALIZED;
        }
        Map<String, GameplayConfigVersion> versions =
                current.gameplayConfig == null ? null : current.gameplayConfig.versions();
        return ConfigFingerprint.ofGameplay(versions);
    }

    private static ActivityConfigCaches requireInstance() {
        ActivityConfigCaches current = instance;
        if (current == null) {
            throw new IllegalStateException("<ActivityConfigCaches> 活动配置缓存尚未初始化：先让 "
                    + "InfrastructureBootstrap.init() 跑到 ActivityConfigInitial（配置链里排在 ConfigCacheInitial 之后的一步）；"
                    + "不要在静态初始化里读配置");
        }
        return current;
    }
}
