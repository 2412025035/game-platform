package com.zyd.game.gameserver.risk;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.LongFunction;

import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.gameserver.scheduler.JobContext;
import com.zyd.game.gameserver.scheduler.ScheduleType;
import com.zyd.game.gameserver.scheduler.SchedulerManager;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.gameserver.user.UserService;
import com.zyd.game.risk.OnlineConcurrencyAnalyzer;
import com.zyd.game.risk.RiskLevel;
import com.zyd.game.risk.RiskSignalResult;

/**
 * <b>在线并发检测任务</b>：定期快照「在线玩家 → 客户端 IP」，算出同 IP 在线号数。
 *
 * <h2>它做什么、不做什么</h2>
 * 只计算并发布结果（{@link RiskOnlineConcurrency}），外加为「同 IP 多号」的玩家补一条
 * 强制采样的行为信号，让离线分析能把它们关联起来。<b>不做任何限制或封禁</b>：
 * 网吧、共享路由、运营商 NAT 都会让正常玩家同 IP，判定必须留给风控服务综合其它信号。
 *
 * <h2>为什么复用行为信号表而不是新表</h2>
 * 明细表刻意不记业务内容；这里只写一条事实（{@code cmd = online_concurrency}、结论
 * {@link RiskSignalResult#ALLOWED}、强制采样），复用现有的批量落库与清理链路，
 * 不新增表、不新增写路径。同 IP 号数本身放在运行期快照与日志里。
 *
 * <h2>为什么单个玩家的异常不能中断整轮</h2>
 * 在线列表在快照与处理之间会变化（玩家掉线），取不到就跳过该玩家，而不是让整轮失败。
 *
 * <p><b>并发</b>：任务在调度线程上单次执行；读在线列表与信号采集都是线程安全的。
 */
public final class RiskOnlineConcurrencyJob implements Runnable {

    /** 默认周期：30 秒。并发号数变化不快，没必要更密。 */
    public static final long DEFAULT_PERIOD_SECONDS = 30L;

    /** 写入明细表时使用的指令字（固定值，便于离线聚合）。 */
    static final String CMD = "online_concurrency";

    private final Map<Long, String> onlineSource;

    private final LongFunction<String> ipOf;

    private final RiskSignalRecorder recorder;

    /**
     * @param onlineSource 在线玩家 → IP 的来源（生产传「在线用户列表 + 会话 IP」）
     * @param ipOf         玩家 id → IP；取不到返回空
     * @param recorder     信号采集器（可空 = 只计算不采集）
     */
    RiskOnlineConcurrencyJob(Map<Long, String> onlineSource, LongFunction<String> ipOf,
                             RiskSignalRecorder recorder) {
        this.onlineSource = onlineSource == null ? Map.of() : onlineSource;
        this.ipOf = ipOf == null ? userId -> null : ipOf;
        this.recorder = recorder;
    }

    /**
     * 生产入口：从 {@link UserService} 取在线玩家，IP 直接来自 {@link User#getIP()}（User 是会话标识）。
     */
    public static RiskOnlineConcurrencyJob production() {
        Map<Long, String> online = new HashMap<>();
        for (Long userId : UserService.instance.getOnlineUserIdList()) {
            User user = UserService.instance.getOnlineUserByUserId(userId);
            if (user != null) {
                online.put(userId, user.getIP());
            }
        }
        return new RiskOnlineConcurrencyJob(online, userId -> online.get(userId),
                RiskSignalRuntime.recorder());
    }

    @Override
    public void run() {
        try {
            List<OnlineConcurrencyAnalyzer.Peer> all = OnlineConcurrencyAnalyzer.analyze(onlineSource);
            RiskOnlineConcurrency.publish(all);
            List<OnlineConcurrencyAnalyzer.Peer> shared = OnlineConcurrencyAnalyzer.shared(all);
            if (!shared.isEmpty()) {
                EngineLogger.defaultLog.info("<RiskOnlineConcurrency> 同 IP 在线多号 {} 个玩家（最高 {} 号同 IP）",
                        shared.size(), shared.get(0).peers());
            }
            for (OnlineConcurrencyAnalyzer.Peer peer : shared) {
                record(peer);
            }
        } catch (RuntimeException e) {
            // 分析是附加能力：一轮失败下一轮照常。
            EngineLogger.defaultLog.warn("<RiskOnlineConcurrency> 本轮分析失败（下一轮继续）：{}", e.getMessage());
        }
    }

    private void record(OnlineConcurrencyAnalyzer.Peer peer) {
        RiskSignalRecorder current = recorder;
        if (current == null || !current.enabled()) {
            return;
        }
        try {
            // force = true：并发多号是稀疏事件，不能因为采样率把它丢掉。
            current.record(peer.userId(), 0L, CMD, null, RiskLevel.L1_OBSERVE,
                    RiskSignalResult.ALLOWED, true);
        } catch (RuntimeException e) {
            // 采集失败不影响计算。
        }
    }

    /**
     * 注册到主调度器。
     *
     * @param periodSeconds 周期（秒）；{@code <= 0} 用默认值
     */
    public static void register(long periodSeconds) {
        long period = periodSeconds <= 0 ? DEFAULT_PERIOD_SECONDS : periodSeconds;
        SchedulerManager.Schedulor.register(new JobContext(production(),
                ScheduleType.WithFixedDelay, period * 1000L, period * 1000L,
                TimeUnit.MILLISECONDS, "RiskOnlineConcurrency"));
    }

    /** 取在线玩家 IP 的便捷函数（用例可替换 UserService 的来源）。 */
    static Optional<String> ipOf(User user) {
        return user == null ? Optional.empty() : Optional.ofNullable(user.getIP());
    }
}
