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

    private final RiskFactAggregator aggregator;

    private final RiskScoringRules rules;

    public RiskScoringJob(RiskFactAggregator aggregator, RiskScoringRules rules) {
        this.aggregator = aggregator;
        this.rules = rules == null ? RiskScoringRules.defaults() : rules;
    }

    @Override
    public void run() {
        try {
            long now = System.currentTimeMillis();
            List<RiskFacts> facts = aggregator.allFacts(now);
            Map<Long, RiskLevel> levels = new HashMap<>();
            int flagged = 0;
            for (RiskFacts fact : facts) {
                RiskScore score = rules.score(fact);
                if (score.level() != RiskLevel.L0_NORMAL) {
                    levels.put(fact.userId(), score.level());
                    flagged++;
                }
            }
            RiskRuntime.updateLocalLevels(levels);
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
     * 注册到主调度器。
     *
     * @param aggregator 聚合器（与采集器共用同一个实例）
     * @param rules      评分规则
     * @param periodSeconds 周期（秒）；{@code <= 0} 用默认值
     */
    public static void register(RiskFactAggregator aggregator, RiskScoringRules rules,
                                long periodSeconds) {
        long period = periodSeconds <= 0 ? DEFAULT_PERIOD_SECONDS : periodSeconds;
        SchedulerManager.Schedulor.register(new JobContext(new RiskScoringJob(aggregator, rules),
                ScheduleType.WithFixedDelay, period * 1000L, period * 1000L,
                TimeUnit.MILLISECONDS, "RiskScoring"));
    }
}
