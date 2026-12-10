package com.zyd.game.misc.config;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>公共配置缓存</b>：{@code CommonConfig} 表的只读快照（键 → 字符串），带周期刷新。
 *
 * <p><b>语义必须与线上既有配置读取口径逐条一致</b>，因为线上配置就是按这套语义读的，
 * 改一处就会变成「配了没生效」：
 * <ul>
 *   <li>{@link #getValueAsString(String)}（无默认值）：键不存在时<b>抛</b>
 *       {@link IllegalArgumentException}，消息里带键名 —— 静默返回 {@code null} 会让空指针出现在很远的地方；</li>
 *   <li>{@link #getValueAsInt(String, int)}：{@code Integer.parseInt(trim(value))}；键不存在 → 默认值；
 *       值不是数字 → <b>抛</b> {@link NumberFormatException}（这是配置写错，必须暴露）；</li>
 *   <li>{@link #getValueAsBoolean(String, boolean)}：{@code Boolean.parseBoolean(trim(value))} ——
 *       注意它<b>只认 "true"</b>（忽略大小写），其它任何值（含 {@code "1"}、{@code "yes"}）都是 {@code false}。
 *       这是最容易误读的一条：配了 {@code "1"} 等于配了 {@code false}。</li>
 * </ul>
 *
 * <p><b>快照语义</b>：{@link #reload()} 读出一张新表后<b>整体替换</b>引用（{@code volatile}），
 * 读线程永远看到"某一时刻完整的表"，不会看到"改了一半"。刷新失败时<b>保留旧快照</b>并向上抛，
 * 由调用方决定记日志还是标记未就绪 —— 不要在这里吞掉：吞掉会让"配置停在旧值"变得无声。
 *
 * <p><b>为什么不在本类里连库</b>：数据来源是 {@link ConfigRowSource}（端口）。
 * 这样"缺失键取默认值""只认 true"这些判据可以<b>不依赖数据库</b>被测到；
 * 真正连库的实现只有 {@link JdbcConfigRowSource} 一个类。
 *
 * <p><b>并发</b>：{@code snapshot} 是 {@code volatile} 的不可变 {@code Map}；
 * {@link #reload()} 与调度起停用 {@link ReentrantLock} 串行化（本模块禁用 {@code synchronized}）。
 * 锁只包住"读库 + 换引用"，且刷新是低频操作（默认 30 秒一次）；<b>读路径不加锁</b>，
 * 所以一次慢刷新不会挡住配置读取。
 *
 * <p><b>边界</b>：只读、只在内存。不写库、不推送热更新（刷新靠 {@link ReloadScheduler} 或手动调用）。
 */
public final class CommonConfigCache {

    /**
     * 表名与列名与外部实现一致（列顺序决定 {@link ConfigRowSource} 的返回值顺序）。
     *
     * <p><b>表名大小写不要改</b>：外部实现写的是 {@code CommonConfig}，线上部署按这个跑通了；
     * Linux 上 {@code lower_case_table_names=0} 时表名区分大小写，改成小写会让查询直接报"表不存在"。
     */
    public static final String SELECT_ALL_SQL = "SELECT Name, Value FROM commonconfig";

    private final ConfigRowSource rowSource;

    private final ReentrantLock reloadLock = new ReentrantLock();

    private volatile Map<String, String> snapshot = Collections.emptyMap();

    private volatile RuntimeException lastReloadFailure;

    /** 刷新次数（含失败）。{@link #reload()} 每次进入就 +1 —— 它是「热更到底在不在跑」的判据。 */
    private final java.util.concurrent.atomic.AtomicLong reloadCount =
            new java.util.concurrent.atomic.AtomicLong();

    /** 刷新失败次数。与 {@link #lastReloadFailure()} 配合：一个是累计量，一个是最近原因。 */
    private final java.util.concurrent.atomic.AtomicLong reloadFailureCount =
            new java.util.concurrent.atomic.AtomicLong();

    /** 最近一次刷新结束的时刻（成功或失败都更新）。 */
    private volatile long lastReloadFinishedAtMS;

    private volatile ReloadScheduler.Handle reloadHandle;

    public CommonConfigCache(ConfigRowSource rowSource) {
        this.rowSource = Objects.requireNonNull(rowSource, "rowSource");
    }

    /**
     * 重新读一遍配置并整体替换快照。
     *
     * @return 本次读到的键数量（给日志用：0 通常意味着表被清空或库连错了）
     * @throws RuntimeException 读库失败时原样抛出，<b>旧快照保持不变</b>
     */
    public int reload() {
        reloadLock.lock();
        reloadCount.incrementAndGet();
        try {
            Map<String, String> loaded = new TreeMap<String, String>();
            List<List<String>> rows = rowSource.query(SELECT_ALL_SQL);
            if (rows == null) {
                throw new IllegalStateException("<CommonConfigCache> 数据来源返回 null（契约要求空表时返回空列表）");
            }
            for (List<String> row : rows) {
                if (row == null || row.size() < 2) {
                    throw new IllegalStateException("<CommonConfigCache> 一行至少要有 2 列（Name, Value），实际 "
                            + (row == null ? "null" : String.valueOf(row.size())) + " 列");
                }
                String name = row.get(0);
                if (name == null || name.trim().isEmpty()) {
                    throw new IllegalStateException("<CommonConfigCache> 配置行的 Name 为空，无法定位是哪一条配置");
                }
                loaded.put(name.trim(), row.get(1));
            }
            this.snapshot = Collections.unmodifiableMap(loaded);
            this.lastReloadFailure = null;
            return loaded.size();
        } catch (RuntimeException e) {
            this.lastReloadFailure = e;
            reloadFailureCount.incrementAndGet();
            throw e;
        } finally {
            lastReloadFinishedAtMS = System.currentTimeMillis();
            reloadLock.unlock();
        }
    }

    /**
     * 启动周期刷新。
     *
     * <p><b>先 reload 再调度</b>：否则前 {@code periodSeconds} 秒里所有键都读不到 ——
     * 而"读不到"在没有默认值的那几个 getter 上会直接抛异常，表现为"启动即失败"。
     */
    public void startReloadScheduler(ReloadScheduler scheduler, long periodSeconds) {
        Objects.requireNonNull(scheduler, "scheduler");
        if (periodSeconds <= 0) {
            throw new IllegalArgumentException("<CommonConfigCache> periodSeconds 必须 > 0，实际 " + periodSeconds);
        }
        reload();
        reloadLock.lock();
        try {
            cancelHandleQuietly();
            this.reloadHandle = scheduler.scheduleWithFixedDelay(this::reloadQuietly, periodSeconds);
        } finally {
            reloadLock.unlock();
        }
    }

    /** 停止周期刷新；<b>幂等</b>，未启动时调用是空操作。 */
    public void stopReloadScheduler() {
        reloadLock.lock();
        try {
            cancelHandleQuietly();
        } finally {
            reloadLock.unlock();
        }
    }

    private void cancelHandleQuietly() {
        if (reloadHandle != null) {
            try {
                reloadHandle.cancel();
            } finally {
                reloadHandle = null;
            }
        }
    }

    /**
     * 周期任务用的包装：<b>吞掉异常</b>。
     *
     * <p>为什么这里可以吞：周期任务抛异常会让调度器<b>停掉后续周期</b>（这是"配置再也不刷新了"最常见的原因），
     * 而失败本身已经被"保留旧快照"承载。异常对象留在 {@link #lastReloadFailure()} 里给健康检查取。
     */
    private void reloadQuietly() {
        try {
            reload();
        } catch (RuntimeException ignored) {
            // 见方法注释：失败原因已记在 lastReloadFailure 上，不在这里重复处理
        }
    }

    /** 最近一次刷新的失败原因；最近一次成功之后就是 {@code null}。给健康检查/日志用。 */
    public RuntimeException lastReloadFailure() {
        return lastReloadFailure;
    }

    /** 刷新次数（含失败）。周期任务每跑一轮 +1 —— 「轮数不涨」就是热更停了。 */
    public long getReloadCount() {
        return reloadCount.get();
    }

    /** 刷新失败次数。 */
    public long getReloadFailureCount() {
        return reloadFailureCount.get();
    }

    /** 最近一次刷新结束的时刻（毫秒，成功或失败都更新）；从未刷新过为 0。 */
    public long getLastReloadFinishedAtMS() {
        return lastReloadFinishedAtMS;
    }

    /**
     * 一行状态串（GM {@code print_info} 与 {@code reload_config} 用）。
     *
     * <p><b>为什么要有它</b>：v1 热更的教训是「跑没跑看不出来，于是没人敢信」。这行把
     * 轮数 / 失败数 / 最近失败类型放在一起，GM 一眼就能判断是「没跑」「跑了但一直失败」还是「正常」。
     */
    public String status() {
        RuntimeException failure = lastReloadFailure;
        return "rounds=" + reloadCount.get()
                + " failures=" + reloadFailureCount.get()
                + " lastFinishedAtMS=" + lastReloadFinishedAtMS
                + (failure == null ? "" : " lastFailure=" + failure.getClass().getSimpleName());
    }

    public String getValueAsString(String key) {
        Objects.requireNonNull(key, "key");
        Map<String, String> current = snapshot;
        if (!current.containsKey(key)) {
            throw new IllegalArgumentException(String.format("<CommonConfigCache> 配置里没有键「%s」"
                    + "（表 CommonConfig；要可选就读 getValueAsString(key, default)）", key));
        }
        return current.get(key);
    }

    public String getValueAsString(String key, String defaultValue) {
        Map<String, String> current = snapshot;
        return current.containsKey(key) ? current.get(key) : defaultValue;
    }

    public int getValueAsInt(String key, int defaultValue) {
        Map<String, String> current = snapshot;
        if (!current.containsKey(key)) {
            return defaultValue;
        }
        return Integer.parseInt(String.valueOf(current.get(key)).trim());
    }

    public long getValueAsLong(String key, long defaultValue) {
        Map<String, String> current = snapshot;
        if (!current.containsKey(key)) {
            return defaultValue;
        }
        return Long.parseLong(String.valueOf(current.get(key)).trim());
    }

    /**
     * 布尔配置：<b>只认 {@code "true"}</b>（忽略大小写），其余一律 {@code false}。
     *
     * <p>这是外部实现的语义，也是本类最容易被误读的一条：写 {@code "1"} / {@code "yes"} / {@code "on"}
     * 都等于 {@code false}，而且没有任何日志。要"更宽容"必须先确认线上配置里没有这些写法。
     */
    public boolean getValueAsBoolean(String key, boolean defaultValue) {
        Map<String, String> current = snapshot;
        if (!current.containsKey(key)) {
            return defaultValue;
        }
        return Boolean.parseBoolean(String.valueOf(current.get(key)).trim());
    }

    /** 当前快照里的所有键（不可变，按字典序）；给诊断/健康检查用。 */
    public Set<String> getKeys() {
        return snapshot.keySet();
    }

    /** 当前快照的只读视图；给"一次读多个键要一致"的场景用。 */
    public Map<String, String> snapshot() {
        return snapshot;
    }
}
