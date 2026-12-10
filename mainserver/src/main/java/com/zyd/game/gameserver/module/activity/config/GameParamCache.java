package com.zyd.game.gameserver.module.activity.config;

import java.util.concurrent.locks.ReentrantLock;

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
 * <p><b>并发</b>：{@link #reload()} 可被调度线程与 {@code reload_config} 同时调用（串行执行），
 * {@link #snapshot()} 无锁。
 */
public final class GameParamCache {

    private final ConfigParamStore store;

    private final String env;

    private final ReentrantLock lock = new ReentrantLock();

    private volatile GameParams snapshot = GameParams.empty();

    private volatile long reloadCount;

    private volatile long reloadFailureCount;

    private volatile String lastFailure = "";

    private volatile long lastReloadFinishedAtMs;

    /**
     * @param store 读取侧（{@code misc.configparam}，已绑定环境）
     * @param env   环境名，只用于状态上报（让人一眼看出读的是哪个环境）
     */
    public GameParamCache(ConfigParamStore store, String env) {
        this.store = store;
        this.env = env;
    }

    /**
     * 重读全部参数并整体换快照。
     *
     * @return 本次读到的键数
     * @throws RuntimeException 读库失败（快照保持上一版；计数与原因已记录）
     */
    public int reload() {
        lock.lock();
        try {
            GameParams next = GameParams.of(store.all(), System.currentTimeMillis());
            snapshot = next;
            reloadCount++;
            lastReloadFinishedAtMs = System.currentTimeMillis();
            return next.size();
        } catch (RuntimeException e) {
            reloadFailureCount++;
            lastFailure = String.valueOf(e.getMessage());
            lastReloadFinishedAtMs = System.currentTimeMillis();
            throw e;
        } finally {
            lock.unlock();
        }
    }

    /** 当前快照（永不返回 {@code null}；还没加载过时是空快照）。 */
    public GameParams snapshot() {
        return snapshot;
    }

    /** 刷新轮数（失败也计数）。 */
    public long reloadCount() {
        return reloadCount;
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
        StringBuilder text = new StringBuilder(96);
        text.append("env=").append(env)
                .append(" keys=").append(snapshot.size())
                .append(" rounds=").append(reloadCount)
                .append(" failures=").append(reloadFailureCount)
                .append(" lastFinishedAtMS=").append(lastReloadFinishedAtMs);
        if (!lastFailure.isEmpty()) {
            text.append(" lastFailure=").append(lastFailure);
        }
        return text.toString();
    }
}
