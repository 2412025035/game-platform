package com.zyd.game.risk;

import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * <b>限频服务</b>：指令入口调一次 {@link #check}，得到「放行 / 限频」。
 *
 * <h2>决策顺序</h2>
 * <ol>
 *   <li><b>白名单</b>：命中则跳过限频（但仍由调用方照常埋点）；</li>
 *   <li><b>风险档位</b>：读当前档位，{@code < L2} 不限频；</li>
 *   <li><b>令牌桶</b>：按「基准规则 × 档位衰减系数」尝试取令牌。</li>
 * </ol>
 *
 * <h2>fail-open</h2>
 * 任何一处拿不到数据（档位缺失、规则未配、时钟异常）都按放行处理。风控是附加保护，
 * 不能因为风控自身故障让玩家不能操作。
 *
 * <h2>数据从哪来</h2>
 * 档位与白名单都是「算好下发」的：风控服务异步算分，把结果写进缓存；本类只读。
 * 这里用两个函数式端口表示，具体缓存实现（Redis 等）在装配时注入，便于用例替换。
 */
public final class ThrottleService {

    /** 读当前风险档位（玩家 id → 档位）；没有记录返回 {@link RiskLevel#L0_NORMAL}。 */
    @FunctionalInterface
    public interface RiskLevelSource {
        RiskLevel levelOf(long userId);
    }

    /** 读当前白名单；整体替换由装配方负责。 */
    @FunctionalInterface
    public interface WhitelistSource {
        RiskWhitelist current();
    }

    private final CommandThrottle throttle;
    private final ThrottleConfig config;
    private final RiskLevelSource levelSource;
    private final WhitelistSource whitelistSource;
    private final String environment;
    private final LongSupplier nowMillis;

    /**
     * @param throttle        令牌桶
     * @param config          限频配置（规则 + 衰减表）
     * @param levelSource     风险档位来源
     * @param whitelistSource 白名单来源
     * @param environment     当前环境（白名单只在此环境生效）
     * @param nowMillis       epoch 毫秒时钟（白名单过期判断）
     */
    public ThrottleService(CommandThrottle throttle, ThrottleConfig config, RiskLevelSource levelSource,
                           WhitelistSource whitelistSource, String environment, LongSupplier nowMillis) {
        this.throttle = Objects.requireNonNull(throttle, "throttle");
        this.config = config == null ? ThrottleConfig.disabled() : config;
        this.levelSource = Objects.requireNonNull(levelSource, "levelSource");
        this.whitelistSource = whitelistSource == null ? () -> RiskWhitelist.EMPTY : whitelistSource;
        this.environment = environment == null ? "prod" : environment;
        this.nowMillis = nowMillis;
    }

    /**
     * 检查一条指令是否放行。
     *
     * @param userId  玩家 id
     * @param cmdKey  指令 key（与配置表一致）
     * @param targets 白名单匹配用的维度值（可空）
     * @return {@code true} 放行；{@code false} 应限频（调用方回「操作过于频繁」并拒绝本条）
     */
    public boolean check(long userId, String cmdKey, Map<WhitelistTargetType, String> targets) {
        try {
            if (whitelistSource.current().hit(targets, environment, nowMillis.getAsLong())) {
                return true;
            }
            RiskLevel level = levelSource.levelOf(userId);
            if (level == null || !level.atLeastThrottle()) {
                return true;
            }
            ThrottleRule base = config.ruleFor(cmdKey);
            if (base == null) {
                return true;
            }
            double factor = config.decayFactor(level);
            ThrottleRule effective = new ThrottleRule(
                    Math.max(1, (int) Math.floor(base.capacity() * factor)),
                    Math.max(0.01, base.refillPerSecond() * factor));
            return throttle.tryAcquire(userId, cmdKey, effective);
        } catch (RuntimeException e) {
            // fail-open：风控自身出错不能阻断玩家。
            return true;
        }
    }
}
