package com.zyd.game.gameserver.module.activity.config;

import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.misc.configparam.ConfigParamStore;

/**
 * <b>运营参数的进程内快照缓存</b>：启动加载一次，之后按周期刷新；刷新失败保留旧快照。
 *
 * <h2>为什么整份缓存，而不是按需查库</h2>
 * 运营参数是<b>几十到几百条的小表</b>，一次 {@code SELECT} 就能整体换掉；而读它的地方
 * 可能在热路径上（一个开关、一个上限）。按需查库等于把数据库放进玩法决策的路径里 ——
 * 库抖一下，玩法就抖。这与 {@code GameplayConfigCache} 的取舍相反：那边缓存的是版本（小）、
 * 内容是「不知道谁会读」的大对象；这边两者都小，所以整份缓存。
 *
 * <h2>失败语义</h2>
 * 刷新失败<b>不换快照</b>（保留上一版继续服务），但失败计数与最近一次原因必须留下 ——
 * 否则 {@code reload_config} 的「刷新成功」会骗人。第一次加载就失败时快照是空的
 * （所有键都走默认值），这与「没配参数」表现相同，所以状态里要看 {@code rounds} 区分。
 *
 * <h2>为什么读路径无锁</h2>
 * 快照是不可变对象，用 {@code volatile} 整体替换；刷新由 {@link ReentrantLock} 串行化。
 * 本模块禁用 {@code synchronized}（JDK 21/26 一致）。
 *
 * <h2>版本行：周期刷新只读一行（2026-12-10 加）</h2>
 * 配了 {@code versionSupplier}（{@code app_config_version} 的一行）之后，周期刷新走
 * {@link #reloadIfChanged()}：<b>先读版本号，变了才拉全表</b>。理由有两层 ——
 * <ul>
 *   <li>代价：全表虽然只有几十到几百行、本机实测一次 {@code SELECT} 0.1~0.5 ms，
 *       但这台库同时被 N 个游戏服按 30 秒轮询，把「N 次全表」压成「N 次单行」更省也更好排障；</li>
 *   <li>可对账：GM 的写应答带 {@code configVersion=N}，游戏服 reload 后回报自己的版本号，
 *       对不上就是没刷到 —— 没版本号时只能人肉对时间。</li>
 * </ul>
 * <b>为什么不用「GM 主动通知」代替轮询</b>：通知会丢（进程重启、网络分区、GM 不知道谁在跑），
 * 丢了之后没有任何东西会去补；轮询是兜底，通知只是把「最多 30 秒」缩成「立刻」。
 * 两条都在，见 {@code docs/reference/config-strategy/ops-params.md} §9.3。
 *
 * <p><b>版本号读失败也要算失败</b>：读版本是刷新的第一步，它失败等价于刷新失败，
 * 所以计数与 {@code lastFailure} 一并记录 —— 否则 {@code reload_config} 会回「成功」，
 * 而实际上这一轮什么都没读到。
 *
 * <p><b>并发</b>：{@link #reload()} / {@link #reloadIfChanged()} 可被调度线程与 {@code reload_config}
 * 同时调用（串行执行），{@link #snapshot()} 无锁。
 */
public final class GameParamCache {

    private final ConfigParamStore store;

    private final String env;

    /**
     * 当前库里的配置版本号；{@code null} = 这个读取侧没有版本行（此时周期刷新退回「每次都拉全表」）。
     */
    private final LongSupplier versionSupplier;

    private final ReentrantLock lock = new ReentrantLock();

    private volatile GameParams snapshot = GameParams.empty();

    private volatile long reloadCount;

    /** 版本没变、跳过全表的轮数（与 {@link #reloadCount()} 一起看能判断轮询是否真的在跑）。 */
    private volatile long skippedRounds;

    private volatile long reloadFailureCount;

    private volatile String lastFailure = "";

    private volatile long lastReloadFinishedAtMs;

    /** 最近一次成功加载时的版本号；从未成功加载是 {@code -1}。排障用。 */
    private volatile long loadedVersion = -1L;

    /**
     * 每次成功加载后的回调（ENV 生效等）；{@code null} = 没有。
     *
     * <p>为什么给 {@code Runnable} 而不是把数据传给它：ENV 行有自己的读取侧
     * （全表 {@code app_config}，含两类 Scope），而本缓存的快照只装 BIZ。
     * 让回调自己去读、自己过滤，比在这里把两类数据拼成一个公共类型更直白。
     */
    private final Runnable onLoaded;

    /**
     * @param store 读取侧（已绑定环境）
     * @param env   环境名，只用于状态上报（让人一眼看出读的是哪个环境）
     */
    public GameParamCache(ConfigParamStore store, String env) {
        this(store, env, null);
    }

    /**
     * @param store           读取侧（已绑定环境）
     * @param env             环境名，只用于状态上报
     * @param versionSupplier 版本号读取（{@code app_config_version} 的一行）；
     *                        {@code null} = 该读取侧没有版本行，{@link #reloadIfChanged()} 退化为
     *                        每次都拉全表（与 {@link #reload()} 相同）
     */
    public GameParamCache(ConfigParamStore store, String env, LongSupplier versionSupplier) {
        this(store, env, versionSupplier, null);
    }

    /**
     * @param onLoaded 每次<b>成功</b>加载后调用的回调（例如把 ENV 行应用到日志级别）；
     *                 {@code null} = 没有。回调在快照替换之后、锁外执行，抛异常只记 WARN，
     *                 不影响本次快照
     */
    public GameParamCache(ConfigParamStore store, String env, LongSupplier versionSupplier, Runnable onLoaded) {
        if (store == null) {
            throw new IllegalArgumentException("store 不能是 null");
        }
        this.store = store;
        this.env = env;
        this.versionSupplier = versionSupplier;
        this.onLoaded = onLoaded;
    }

    /**
     * 重读全部参数并整体换快照；<b>不看版本号，强制拉一次</b>。
     *
     * <p>用于「刚启动」「GM 一键发布后立刻生效」「运维手动 reload」—— 这些场景要的是
     * 「现在就读一遍」，而不是「版本号变了才读」。
     *
     * @return 本次读到的键数
     * @throws RuntimeException 读库失败（快照保持上一版；计数与原因已记录）
     */
    public int reload() {
        return reload(true);
    }

    /**
     * 版本号变了才重读，否则只读一行版本号就返回。
     *
     * <p>周期刷新用这个（每 30 秒一次）。<b>没有版本行时等价于 {@link #reload()}</b> ——
     * 不能因为「没有版本号」就跳过刷新，那会让旧表在迁移期永久停在第一版。
     *
     * @return 本次快照的键数（跳过时返回当前快照的大小，不是 0）
     * @throws RuntimeException 读版本号或读全表失败（快照保持上一版；计数与原因已记录）
     */
    public int reloadIfChanged() {
        return reload(false);
    }

    private int reload(boolean force) {
        lock.lock();
        try {
            long version = -1L;
            if (versionSupplier != null) {
                try {
                    version = versionSupplier.getAsLong();
                } catch (RuntimeException e) {
                    recordFailure(e);
                    throw e;
                }
                if (!force && version == loadedVersion) {
                    skippedRounds++;
                    return snapshot.size();
                }
            }
            GameParams next;
            try {
                next = GameParams.of(store.all(), System.currentTimeMillis());
            } catch (RuntimeException e) {
                recordFailure(e);
                throw e;
            }
            snapshot = next;
            reloadCount++;
            loadedVersion = version;
            lastReloadFinishedAtMs = System.currentTimeMillis();
        } finally {
            lock.unlock();
        }
        // 锁外执行：回调可能读库（ENV 行）或改日志框架，不该拖住其它刷新者。
        if (onLoaded != null) {
            try {
                onLoaded.run();
            } catch (RuntimeException e) {
                lastFailure = "onLoaded: " + e.getMessage();
                MainLogger.defaultLog.warn("<GameParamCache> 加载后回调失败（快照已更新）：{}", e.getMessage());
            }
        }
        return snapshot.size();
    }

    private void recordFailure(RuntimeException e) {
        reloadFailureCount++;
        lastFailure = String.valueOf(e.getMessage());
        lastReloadFinishedAtMs = System.currentTimeMillis();
    }

    /** 当前快照（永不返回 {@code null}；还没加载过时是空快照）。 */
    public GameParams snapshot() {
        return snapshot;
    }

    /** 刷新轮数（失败也计数；<b>跳过全表的轮不计入</b>）。 */
    public long reloadCount() {
        return reloadCount;
    }

    /** 版本号没变、跳过全表的轮数（与 {@link #reloadCount()} 之和 = {@link #reloadIfChanged()} 调用次数）。 */
    public long skippedRounds() {
        return skippedRounds;
    }

    /** 最近一次成功加载时的配置版本号；从未成功加载、或读取侧没有版本行时是 {@code -1}。 */
    public long loadedVersion() {
        return loadedVersion;
    }

    /** 刷新失败次数。 */
    public long reloadFailureCount() {
        return reloadFailureCount;
    }

    /** 最近一次失败原因；从未失败过是空串。 */
    public String lastFailure() {
        return lastFailure;
    }

    /** 最近一次刷新结束时刻（epoch 毫秒）；从未刷新是 0。 */
    public long lastReloadFinishedAtMs() {
        return lastReloadFinishedAtMs;
    }

    /** 一行状态（{@code reload_config} / {@code print_info} 的应答用）。 */
    public String status() {
        StringBuilder text = new StringBuilder(128);
        text.append("env=").append(env)
                .append(" keys=").append(snapshot.size())
                .append(" rounds=").append(reloadCount)
                .append(" skipped=").append(skippedRounds)
                .append(" version=").append(loadedVersion)
                .append(" failures=").append(reloadFailureCount)
                .append(" lastFinishedAtMS=").append(lastReloadFinishedAtMs);
        if (!lastFailure.isEmpty()) {
            text.append(" lastFailure=").append(lastFailure);
        }
        return text.toString();
    }
}
