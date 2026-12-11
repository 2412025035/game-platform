package com.zyd.game.gameserver.config;

import com.zyd.game.gameserver.monitor.EngineCounterSink;

/**
 * <b>配置刷新失败计数 → 指标出口</b>：把两个配置缓存的累计失败数按<b>增量</b>推给
 * {@link EngineCounterSink}，于是 GM {@code print_info} 的 {@code counters.*} 行里能读到
 * <pre>
 *   counters.ConfigReload|common|failures:3
 *   counters.ConfigReload|packageState|failures:0
 * </pre>
 *
 * <h2>为什么需要它</h2>
 * {@link ConfigCaches} 的状态上报任务原先只有「失败计数<b>变化</b>时打一条 WARN」这一个信号 ——
 * 那是<b>日志</b>，不是<b>读数</b>：日志翻不出「累计失败多少次」，也接不进任何采集端。
 * 指标出口（{@code EngineCounterSink}）2026-11-23 起已经是进程内聚合实现，缺的只是
 * 「配置刷新没往里打点」这一处接线。
 *
 * <h2>为什么推增量而不是推绝对值</h2>
 * {@link EngineCounterSink#increaseCounter} 只能累加（它没有 set 语义），而缓存自己记的是累计数。
 * 所以这里记住上一次看到的数，只把<b>差额</b>推出去：出口的读数与缓存的 {@code failures}
 * 在<b>进程生命周期内</b>一致。
 *
 * <h2>为什么负增量不推</h2>
 * 缓存的计数只增不减（{@code AtomicLong} 只在失败分支 +1，没有重置路径）。真出现下降说明
 * 有人重建了缓存 —— 那时出口里的历史读数已经存在，<b>减去它</b>会让读数倒退，
 * 比「偏大」更难解释（读数倒退看起来像采集端出了问题）。所以下降只回报给调用方去打日志，
 * 不改出口。
 *
 * <h2>并发</h2>
 * 只在状态上报任务（{@code scheduleWithFixedDelay}，不重叠）里调用，所以 {@code last*} 是普通字段。
 * 若将来要从多处调用，必须换成 {@code AtomicLong} 或加锁 —— 现在的实现会丢增量。
 *
 * <h2>出口契约</h2>
 * 注入的出口必须<b>自己不抛</b>（{@link EngineCounterSink} 吞掉一切异常并计入 {@code dropped}）。
 * 抛出去会让状态上报任务被调度器停掉，那之后连 WARN 也没有了。
 */
final class ReloadFailureReporter {

    /** 指标一级键；{@code print_info} 的 {@code counters.ConfigReload|…} 就是它。 */
    static final String KEY_CATEGORY = "ConfigReload";

    /** 指标名。只登记「失败数」：轮数由 {@code print_info} 的 {@code configReload} 行直接读缓存。 */
    static final String KEY_METRIC_FAILURES = "failures";

    /** 缓存名，与 {@code reloadStatus()} 里的段名一致（{@code common[...] packageState[...]}）。 */
    static final String CACHE_COMMON = "common";

    static final String CACHE_PACKAGE_STATE = "packageState";

    /**
     * 计数出口。默认是 {@link EngineCounterSink}；用例注入记录器，从而能断言
     * 「推了哪几条、增量是多少」，而不必去读进程级单例。
     */
    interface CounterSink {

        void increaseCounter(long increment, Object... keys);
    }

    private final CounterSink sink;

    private long lastCommonFailures;

    private long lastPackageStateFailures;

    ReloadFailureReporter() {
        this(EngineCounterSink.INSTANCE::increaseCounter);
    }

    ReloadFailureReporter(CounterSink sink) {
        this.sink = sink;
    }

    /**
     * 推一次增量，并回报失败总数的变化。
     *
     * @param commonFailures      公共配置缓存的累计失败数
     * @param packageStateFailures 包状态配置缓存的累计失败数
     * @return 失败总数的变化量：{@code >0} 新增失败、{@code <0} 计数被重置、{@code 0} 没变化
     */
    long report(long commonFailures, long packageStateFailures) {
        long previousTotal = lastCommonFailures + lastPackageStateFailures;
        if (commonFailures > lastCommonFailures) {
            sink.increaseCounter(commonFailures - lastCommonFailures,
                    KEY_CATEGORY, CACHE_COMMON, KEY_METRIC_FAILURES);
        }
        if (packageStateFailures > lastPackageStateFailures) {
            sink.increaseCounter(packageStateFailures - lastPackageStateFailures,
                    KEY_CATEGORY, CACHE_PACKAGE_STATE, KEY_METRIC_FAILURES);
        }
        lastCommonFailures = commonFailures;
        lastPackageStateFailures = packageStateFailures;
        return commonFailures + packageStateFailures - previousTotal;
    }
}