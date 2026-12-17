package com.zyd.game.risk;

/**
 * <b>采样策略</b>：不是所有指令都全采，但风险高的必须全采。
 *
 * <h2>为什么必须采样</h2>
 * 量级估算：1 万 QPS、一条记录 100 字节，全量就是约 86 GB/天。明细的用途是事后溯源，
 * 不是实时判定，所以不需要每条都留。
 *
 * <h2>规则（风险高的全采，风险低的重采）</h2>
 * <ul>
 *   <li>已被处置的玩家（档位 {@code >= L1}）：全采；</li>
 *   <li>{@link CommandType#VALUE} 类指令：全采（交易是稀缺且高价值的）；</li>
 *   <li>白名单 / 新号：由调用方传 {@code force}，全采（只免限制、不免采集）；</li>
 *   <li>其余：按 {@link #normalRate} 采样。</li>
 * </ul>
 *
 * <h2>为什么是确定性哈希而不是随机数</h2>
 * 同一条事件（同一用户、指令、时刻）在重放或排障时应当得到同一个结论，
 * 而且不用初始化随机源。哈希只混入这三个字段，不读任何业务内容。
 */
public record RiskSignalSamplingPolicy(double normalRate, double valueRate, double disposedRate) {

    /** 默认：普通 5%、价值类全采、已处置全采。 */
    public static final RiskSignalSamplingPolicy DEFAULT =
            new RiskSignalSamplingPolicy(0.05, 1.0, 1.0);

    public RiskSignalSamplingPolicy {
        requireRate("normalRate", normalRate);
        requireRate("valueRate", valueRate);
        requireRate("disposedRate", disposedRate);
    }

    /** 全部采集（联调 / 小服）。 */
    public static RiskSignalSamplingPolicy all() {
        return new RiskSignalSamplingPolicy(1.0, 1.0, 1.0);
    }

    /** 全部不采（关闭开关时用；连间隔跟踪也应当一起关）。 */
    public static RiskSignalSamplingPolicy none() {
        return new RiskSignalSamplingPolicy(0.0, 0.0, 0.0);
    }

    /**
     * 这条事件要不要落库。
     *
     * @param userId 玩家 id
     * @param cmd    指令字
     * @param tsMs   服务端时刻
     * @param level  当前档位（{@code null} 视为 L0）
     * @param type   指令分类（{@code null} 按普通处理）
     * @param force  调用方已知必须全采（白名单 / 新号）
     * @return {@code true} = 落库
     */
    public boolean sample(long userId, String cmd, long tsMs, RiskLevel level, CommandType type,
                          boolean force) {
        if (force) {
            return true;
        }
        double rate;
        if (level != null && level.ordinal() >= RiskLevel.L1_OBSERVE.ordinal()) {
            rate = disposedRate;
        } else if (type == CommandType.VALUE) {
            rate = valueRate;
        } else {
            rate = normalRate;
        }
        if (rate >= 1.0) {
            return true;
        }
        if (rate <= 0.0) {
            return false;
        }
        long hash = mix(userId * 0x9E3779B97F4A7C15L ^ ((long) cmd.hashCode() << 32) ^ tsMs);
        double uniform = (hash >>> 11) * 0x1.0p-53;
        return uniform < rate;
    }

    private static long mix(long value) {
        long z = value + 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private static void requireRate(String name, double rate) {
        if (!(rate >= 0.0 && rate <= 1.0)) {
            throw new IllegalArgumentException(name + " 必须在 [0, 1] 内：" + rate);
        }
    }
}
