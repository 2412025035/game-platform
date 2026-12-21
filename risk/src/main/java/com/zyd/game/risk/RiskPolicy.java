package com.zyd.game.risk;

import java.util.List;
import java.util.Map;

/**
 * <b>每款游戏一份的风控策略（纯数据）</b>：阈值、信任、手机端参数。
 *
 * <h2>为什么要集中成一份</h2>
 * 同样的阈值现在散在组合根里（评分规则、决策规则、登录偏差、PoW 难度），
 * 改一款游戏的配置要碰三四个进程。集中成一份不可变对象后，各进程只读自己关心的字段，
 * 文本格式由 {@link RiskPolicyCodec} 解析。
 *
 * <h2>为什么带默认值</h2>
 * 没配策略文件的部署必须与现在完全一样：{@link #defaults()} 就是现有各处的默认值。
 *
 * @param thresholds 决策阈值
 * @param trust      信任分级
 * @param mobile     手机端 / 客户端上报
 */
public record RiskPolicy(Thresholds thresholds, Trust trust, Mobile mobile) {

    public RiskPolicy {
        thresholds = thresholds == null ? Thresholds.DEFAULT : thresholds;
        trust = trust == null ? Trust.DEFAULT : trust;
        mobile = mobile == null ? Mobile.DEFAULT : mobile;
    }

    public static RiskPolicy defaults() {
        return new RiskPolicy(Thresholds.DEFAULT, Trust.DEFAULT, Mobile.DEFAULT);
    }

    /**
     * 决策阈值（与 GM 的 {@code RiskDecisionRules.Thresholds} 同义）。
     *
     * @param accountsForL5 单设备/单 IP 关联账号数达到它 → L5
     * @param loginFailuresForL4 登录失败达到它 → L4
     * @param throttleHitsForL4  限频命中达到它 → L4
     * @param gateRejectsForL4   门禁拒绝达到它 → L4
     * @param maxRepeatForL5     周期连击达到它 → L5
     * @param minIntervalMsForL4 最小间隔不超过它 → L4
     */
    public record Thresholds(long accountsForL5, long loginFailuresForL4, long throttleHitsForL4,
                             long gateRejectsForL4, int maxRepeatForL5, long minIntervalMsForL4) {

        public static final Thresholds DEFAULT = new Thresholds(10, 20, 50, 20, 12, 20);

        public Thresholds {
            if (accountsForL5 <= 0 || loginFailuresForL4 <= 0 || throttleHitsForL4 <= 0
                    || gateRejectsForL4 <= 0 || maxRepeatForL5 <= 0 || minIntervalMsForL4 < 0) {
                throw new IllegalArgumentException("阈值必须为正（minIntervalMsForL4 可为 0）");
            }
        }
    }

    /**
     * 信任分级。
     *
     * @param trustedRequiresRealName 升到可信是否必须有实名
     * @param trustedMinConsecutiveDays 升到可信所需的最少连续登录天数
     */
    public record Trust(boolean trustedRequiresRealName, int trustedMinConsecutiveDays) {

        public static final Trust DEFAULT = new Trust(true, 7);

        public Trust {
            if (trustedMinConsecutiveDays <= 0) {
                throw new IllegalArgumentException("trustedMinConsecutiveDays 必须为正："
                        + trustedMinConsecutiveDays);
            }
        }
    }

    /**
     * 手机端 / 客户端上报参数。
     *
     * @param maxClockSkewMs      客户端时间戳允许的最大偏差（桌面 5 分钟、手机默认 10 分钟）
     * @param powDifficultyByClass 机型档位（{@code low} / {@code mid} / {@code high}）→ PoW 难度比特
     * @param reportBatchSize     批量上报的单批上限
     * @param reportRetrySeconds  重试间隔（秒，升序）
     */
    public record Mobile(long maxClockSkewMs, Map<String, Integer> powDifficultyByClass,
                         int reportBatchSize, List<Integer> reportRetrySeconds) {

        /** 机型档位的合法名字。 */
        public static final List<String> DEVICE_CLASSES = List.of("low", "mid", "high");

        public static final Mobile DEFAULT = new Mobile(10 * 60_000L,
                Map.of("low", 16, "mid", 18, "high", 20), 20, List.of(5, 30, 120));

        public Mobile {
            if (maxClockSkewMs <= 0) {
                throw new IllegalArgumentException("maxClockSkewMs 必须为正：" + maxClockSkewMs);
            }
            powDifficultyByClass = powDifficultyByClass == null ? Map.of() : Map.copyOf(powDifficultyByClass);
            for (Map.Entry<String, Integer> entry : powDifficultyByClass.entrySet()) {
                if (!DEVICE_CLASSES.contains(entry.getKey())) {
                    throw new IllegalArgumentException("未知机型档位：" + entry.getKey()
                            + "（允许 " + DEVICE_CLASSES + "）");
                }
                if (entry.getValue() == null || entry.getValue() < 1
                        || entry.getValue() > ProofOfWork.MAX_DIFFICULTY_BITS) {
                    throw new IllegalArgumentException("PoW 难度越界（1.." + ProofOfWork.MAX_DIFFICULTY_BITS
                            + "）：" + entry.getKey() + "=" + entry.getValue());
                }
            }
            if (reportBatchSize <= 0) {
                throw new IllegalArgumentException("reportBatchSize 必须为正：" + reportBatchSize);
            }
            reportRetrySeconds = reportRetrySeconds == null ? List.of() : List.copyOf(reportRetrySeconds);
            int previous = -1;
            for (Integer seconds : reportRetrySeconds) {
                if (seconds == null || seconds <= previous) {
                    throw new IllegalArgumentException("reportRetrySeconds 必须是严格递增的非负整数：" + reportRetrySeconds);
                }
                previous = seconds;
            }
        }

        /**
         * 某机型档位的 PoW 难度：未配置的档位回落到 {@code mid}，再回落到 18。
         *
         * <p>未知档位按 {@code mid}：低端机不能给高难度（会卡死登录），高端机也不必给低难度，
         * 中间值是不会把人挡在门外又保留成本的一档。
         */
        public int powDifficultyBits(String deviceClass) {
            Integer exact = deviceClass == null ? null : powDifficultyByClass.get(deviceClass);
            if (exact != null) {
                return exact;
            }
            Integer mid = powDifficultyByClass.get("mid");
            return mid != null ? mid : 18;
        }
    }
}
