package com.zyd.game.gameserver.monitor;

import com.zyd.game.gameserver.log.MainLogger;

import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <b>计数器出口</b>：把「指标 +1」在进程内聚合成可读的读数，并且<b>永不抛异常</b>。
 *
 * <h2>数值去哪了（2026-11-23 起）</h2>
 * 外部监控栈退出后这里一度是空实现，只打一条「没有后端」的 INFO —— 于是调度器的四个计数
 * （{@code SubmitTaskNum} / {@code FinishedTaskNum} / {@code RunningTaskCostTimeNS} /
 * {@code TaskAsyncDelayTimeNS}）只能靠日志间接猜。现在改为<b>进程内按「键路径」聚合</b>，
 * 由 GM {@code print_info} 输出 {@code counters.*} 行读取：
 * <pre>
 *   counters.seriesCount:8
 *   counters.SchedulerStatus|main|DailyJob|SubmitTaskNum:3
 *   counters.dropped:0        （只在丢弃过时出现）
 * </pre>
 * GM 通道。2026-12-17 起新增 Prometheus 出口：{@link LegacySeriesBridge} 在抓取前把这里的
 * 键路径映射为带标签的 Micrometer 指标，调用点（{@code SchedulerJobMonitor} 的四个计数）
 * 不用动，GM 输出格式也不变。键名与调用时机是已经定好的口径，改名会同时影响两条读数路径。
 *
 * <h2>三条必须知道的行为</h2>
 * <ul>
 *   <li><b>永不抛</b>：调用点在调度器热路径上（每个 job 四次）。任何异常都吞掉并计入
 *       {@code dropped}，绝不能让「观测」把调度搞停摆；</li>
 *   <li><b>键路径即序列名</b>：{@code increaseCounter(n, "SchedulerStatus", name, jobType, metric)}
 *       聚合到 {@code SchedulerStatus|name|jobType|metric}。分隔符是 {@code |}，所以键里含
 *       {@code |} 会与别的序列撞名 —— 现有键（{@code SchedulerStatus} / 作业类型 / 指标名）
 *       都不含它；新增键时先确认这一点；</li>
 *   <li><b>序列数有上限</b>（默认 {@value #DEFAULT_MAX_SERIES}）：作业类型是外部给的字符串，
 *       无上限会变成内存泄漏。超限后<b>新序列被丢弃</b>并打一条 WARN（只一次），
 *       已有序列继续累加 —— 丢弃数在 {@code counters.dropped} 里可见。</li>
 * </ul>
 *
 * <h2>并发</h2>
 * {@link ConcurrentHashMap} + 每个序列一个 {@link AtomicLong}，无锁读；容量检查与插入之间
 * 存在竞态，所以「上限」是近似的（并发下可能略超）。读路径 {@link #snapshot()} 不加锁，
 * 拿到的是一致性快照（逐项读 {@code get()}，不保证同一瞬间）。
 *
 * <h2>为什么是「键路径」而不是固定字段</h2>
 * 调用方给的键层级是「类别 → 调度器名 → 作业类型 → 指标名」，作业类型是运行期才知道的；
 * 写死成四个字段就只能记总量，无法回答「是哪个作业在堆积」。
 */
public final class EngineCounterSink {

    /** 序列数上限：4 个指标 × 60 余种作业类型仍有富余，同时挡住「作业类型被拼成无限多」的泄漏。 */
    static final int DEFAULT_MAX_SERIES = 256;

    public static final EngineCounterSink INSTANCE = new EngineCounterSink(DEFAULT_MAX_SERIES);

    /** 键路径分隔符；见类注释「键路径即序列名」。 */
    static final char KEY_SEPARATOR = '|';

    private final int maxSeries;

    private final ConcurrentHashMap<String, AtomicLong> series = new ConcurrentHashMap<String, AtomicLong>();

    /** 被丢弃的调用次数（键非法 / 超上限 / 内部异常）。 */
    private final AtomicLong dropped = new AtomicLong();

    /** 一次性提示：计数器已接通（避免每次启动都被问「指标去哪了」）。 */
    private final AtomicBoolean noticed = new AtomicBoolean(false);

    /** 一次性告警：超上限（只报一次，否则热路径会把日志刷爆）。 */
    private final AtomicBoolean overflowWarned = new AtomicBoolean(false);

    /**
     * 测试用构造器（可指定上限）。
     *
     * <p>生产只通过 {@link #INSTANCE} 使用：进程内只应有一个出口，否则 {@code print_info}
     * 读到的只是其中一个实例的数值。
     */
    EngineCounterSink(int maxSeries) {
        this.maxSeries = Math.max(1, maxSeries);
    }

    /**
     * 计数 +{@code increment}。
     *
     * <p>成本：每次一次短字符串拼接 + 一次哈希查找 + 一次原子加法。调用点在调度器上
     * （每个 job 四次），可以接受；不要在消息级热路径上新增调用。
     *
     * @param increment 增量
     * @param keys      指标键路径（顺序即层级）；为空、含 {@code null} 或空串时整次调用被丢弃
     */
    public void increaseCounter(long increment, Object... keys) {
        try {
            String name = seriesName(keys);
            if (name == null) {
                dropped.incrementAndGet();
                return;
            }
            AtomicLong counter = series.get(name);
            if (counter == null) {
                if (series.size() >= maxSeries) {
                    dropped.incrementAndGet();
                    if (overflowWarned.compareAndSet(false, true)) {
                        MainLogger.defaultLog.warn("<EngineCounterSink> 计数序列数已达上限 {}，新的序列被丢弃"
                                + "（已有序列继续累加；丢弃总数在 print_info 的 counters.dropped 里）。"
                                + "被丢弃的首个键路径：{}。作业类型数量异常多时先查它是不是被拼成了唯一值",
                                maxSeries, name);
                    }
                    return;
                }
                counter = series.computeIfAbsent(name, key -> new AtomicLong());
            }
            counter.addAndGet(increment);
            if (noticed.compareAndSet(false, true)) {
                MainLogger.defaultLog.info("<EngineCounterSink> 计数器已接通调用点并在进程内聚合；"
                        + "用 GM print_info 的 counters.* 行读取；配置 metrics.port 后也可由 "
                        + "Prometheus 抓取 /metrics。首个键路径：{}", name);
            }
        } catch (Throwable ignored) {
            // 观测失败不影响业务：计入 dropped，绝不把异常抛回调度线程。
            dropped.incrementAndGet();
        }
    }

    /**
     * 当前所有序列的读数（按序列名升序，便于人读与用例断言）。
     *
     * <p>不加锁：逐项读原子值，不保证同一瞬间；对「看趋势」足够。
     */
    public SortedMap<String, Long> snapshot() {
        SortedMap<String, Long> copy = new TreeMap<String, Long>();
        for (Map.Entry<String, AtomicLong> entry : series.entrySet()) {
            copy.put(entry.getKey(), entry.getValue().get());
        }
        return copy;
    }

    /**
     * 读取单条序列的当前值；序列不存在时返回 {@code 0}。
     *
     * <p>供 Prometheus 桥接注册 {@code Gauge} 时作为 supplier 使用：Micrometer 每次抓取
     * 都直接读这里的 {@link AtomicLong}，而不是在同步时复制累计值后再累加 —— 后者会在
     * 「每次抓取都 sync」的路径上重复计数。
     */
    public long value(String seriesName) {
        AtomicLong counter = series.get(seriesName);
        return counter == null ? 0L : counter.get();
    }

    /** 已登记的序列数。 */
    public int seriesCount() {
        return series.size();
    }

    /** 被丢弃的调用次数（键非法 / 超上限 / 内部异常）。 */
    public long droppedCount() {
        return dropped.get();
    }

    /**
     * 把键路径拼成序列名；键为空、含 {@code null} 或空串时返回 {@code null}（调用方丢弃）。
     *
     * <p>为什么不把空键渲染成 {@code "(unnamed)"}：那样不同来源的空键会混成同一个序列，
     * 读数看起来正常却无法定位是谁报的 —— 宁可丢弃并在 {@code dropped} 里可见。
     */
    static String seriesName(Object[] keys) {
        if (keys == null || keys.length == 0) {
            return null;
        }
        StringBuilder name = new StringBuilder(48);
        for (int i = 0; i < keys.length; i++) {
            Object key = keys[i];
            if (key == null) {
                return null;
            }
            String text = key instanceof String ? (String) key : String.valueOf(key);
            if (text.isEmpty()) {
                return null;
            }
            if (i > 0) {
                name.append(KEY_SEPARATOR);
            }
            name.append(text);
        }
        return name.toString();
    }
}
