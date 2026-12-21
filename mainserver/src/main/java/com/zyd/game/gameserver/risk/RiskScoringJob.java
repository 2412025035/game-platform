package com.zyd.game.gameserver.risk;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.gameserver.scheduler.JobContext;
import com.zyd.game.gameserver.scheduler.ScheduleType;
import com.zyd.game.gameserver.scheduler.SchedulerManager;
import com.zyd.game.risk.RiskFactAggregator;
import com.zyd.game.risk.RiskFacts;
import com.zyd.game.risk.RiskLevel;
import com.zyd.game.risk.RiskScore;
import com.zyd.game.risk.RiskScoringRules;

/**
 * <b>本地评分任务</b>：定期把聚合事实算成分数，发布到 {@link RiskRuntime} 的本地档位。
 *
 * <h2>为什么是独立任务而不是在热路径里算</h2>
 * 评分要遍历窗口、比较阈值，放在每条指令上会白白消耗；放在调度线程上，
 * 热路径只做一次廉价的 {@code onFact} 计数，档位读路径仍是 volatile 读。
 *
 * <h2>为什么只发布有风险的玩家</h2>
 * 窗口里绝大多数是 L0；只把 {@code >= L1} 的写进表，表小、读路径的 Map 也更小。
 * 分数降到 L0 的玩家会在下一轮从表里消失（整体替换，不留旧档位）。
 *
 * <h2>为什么本地最高只到 L3</h2>
 * 封禁、挑战必须来自风控服务与人工确认；本地规则只负责「明显机械化时先降档」。
 *
 * <p><b>并发</b>：任务在调度线程上单次执行；读聚合器是加锁快照，发布是 volatile 整体替换。
 */
public final class RiskScoringJob implements Runnable {

    /** 默认周期：10 秒。评分是慢变量，没必要更密。 */
    public static final long DEFAULT_PERIOD_SECONDS = 10L;

    /** 本机作为信号来源的短名（与登录服的 {@code ls} 区分，决策面按来源分键合并）。 */
    public static final String SOURCE = "gs";

    private final RiskFactAggregator aggregator;

    /** 序列特征聚合器；{@code null} = 不看机械度（只按计数与间隔评分）。 */
    private final com.zyd.game.risk.SequenceFeatureAggregator sequences;

    private final RiskScoringRules rules;

    /** 决策面信号写入端；{@code null} = 不发布（只做本地评分）。 */
    private final com.zyd.game.risk.RiskSignalWriter signalWriter;

    public RiskScoringJob(RiskFactAggregator aggregator, RiskScoringRules rules) {
        this(aggregator, rules, null);
    }

    /**
     * @param sequences 序列特征聚合器；{@code null} = 不看机械度
     */
    public RiskScoringJob(RiskFactAggregator aggregator, RiskScoringRules rules,
                          com.zyd.game.risk.SequenceFeatureAggregator sequences) {
        this(aggregator, rules, sequences, null);
    }

    /**
     * @param signalWriter 决策面信号写入端；{@code null} = 不发布
     */
    public RiskScoringJob(RiskFactAggregator aggregator, RiskScoringRules rules,
                          com.zyd.game.risk.SequenceFeatureAggregator sequences,
                          com.zyd.game.risk.RiskSignalWriter signalWriter) {
        this.aggregator = aggregator;
        this.rules = rules == null ? RiskScoringRules.defaults() : rules;
        this.sequences = sequences;
        this.signalWriter = signalWriter;
    }

    @Override
    public void run() {
        try {
            long now = System.currentTimeMillis();
            List<RiskFacts> facts = aggregator.allFacts(now);
            Map<Long, RiskLevel> levels = new HashMap<>();
            int flagged = 0;
            for (RiskFacts fact : facts) {
                // 机械度是附加特征：取不到（未装配）时按「没有」处理，不影响原有规则。
                double likeness = sequences == null ? -1 : sequences.maxLikeness(fact.userId(), now);
                RiskScore score = rules.score(fact, likeness);
                if (score.level() != RiskLevel.L0_NORMAL) {
                    levels.put(fact.userId(), score.level());
                    flagged++;
                }
            }
            RiskRuntime.updateLocalLevels(levels);
            publishEntitySignals(facts, now);
            if (flagged > 0) {
                EngineLogger.defaultLog.info("<RiskScoring> 本轮 {} 个在线玩家，{} 个降档（本地最高 L3）",
                        facts.size(), flagged);
            }
        } catch (RuntimeException e) {
            // 评分是附加能力：一轮失败下一轮照常，旧档位保留到下一轮成功为止。
            EngineLogger.defaultLog.warn("<RiskScoring> 本轮评分失败（下一轮继续）：{}", e.getMessage());
        }
    }

    /**
     * 把玩家维度的聚合事实写成实体信号（决策面的输入）。
     *
     * <p>只写「有东西可看」的玩家（任一计数非零）：写一个全零的键只会让决策面多读一次、
     * 多算一次 L0。写入失败逐条吞掉并计数，不影响评分。
     */
    private void publishEntitySignals(List<RiskFacts> facts, long now) {
        com.zyd.game.risk.RiskSignalWriter sink = signalWriter;
        if (sink == null || facts.isEmpty()) {
            return;
        }
        int written = 0;
        for (RiskFacts fact : facts) {
            if (fact.throttled() == 0 && fact.gateRejected() == 0 && fact.maxRepeat() < 2
                    && fact.total() == 0) {
                continue;
            }
            try {
                sink.write(new com.zyd.game.risk.RiskEntitySignal("u",
                        Long.toString(fact.userId()), SOURCE, now, 0, 0, fact.throttled(),
                        fact.gateRejected(), fact.maxRepeat(), fact.minIntervalMs(), "BASIC"));
                written++;
            } catch (RuntimeException e) {
                // 信号是分析数据：写不进去只影响这一轮的分析。
            }
        }
        if (written > 0) {
            EngineLogger.defaultLog.info("<RiskScoring> 已发布 {} 条实体信号（决策面输入）", written);
        }
    }

    /**
     * 注册到主调度器。
     *
     * @param aggregator 聚合器（与采集器共用同一个实例）
     * @param rules      评分规则
     * @param periodSeconds 周期（秒）；{@code <= 0} 用默认值
     */
    public static void register(RiskFactAggregator aggregator, RiskScoringRules rules,
                                long periodSeconds) {
        register(aggregator, rules, null, periodSeconds);
    }

    /**
     * 注册到主调度器（带序列特征）。
     *
     * @param aggregator 聚合器（与采集器共用同一个实例）
     * @param rules      评分规则
     * @param sequences  序列特征聚合器；{@code null} = 不看机械度
     * @param periodSeconds 周期（秒）；{@code <= 0} 用默认值
     */
    public static void register(RiskFactAggregator aggregator, RiskScoringRules rules,
                                com.zyd.game.risk.SequenceFeatureAggregator sequences,
                                long periodSeconds) {
        register(aggregator, rules, sequences, null, periodSeconds);
    }

    /**
     * 注册到主调度器（带序列特征与决策面信号发布）。
     *
     * @param signalWriter 决策面信号写入端；{@code null} = 不发布
     * @param periodSeconds 周期（秒）；{@code <= 0} 用默认值
     */
    public static void register(RiskFactAggregator aggregator, RiskScoringRules rules,
                                com.zyd.game.risk.SequenceFeatureAggregator sequences,
                                com.zyd.game.risk.RiskSignalWriter signalWriter,
                                long periodSeconds) {
        long period = periodSeconds <= 0 ? DEFAULT_PERIOD_SECONDS : periodSeconds;
        SchedulerManager.Schedulor.register(new JobContext(
                new RiskScoringJob(aggregator, rules, sequences, signalWriter),
                ScheduleType.WithFixedDelay, period * 1000L, period * 1000L,
                TimeUnit.MILLISECONDS, "RiskScoring"));
    }
}
