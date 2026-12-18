package com.zyd.game.risk;

import java.util.EnumMap;
import java.util.Map;

/**
 * <b>IP 风险策略（纯计算）</b>：把号段类别换算成建议验证等级。
 *
 * <h2>为什么最高只到 L4（挑战）</h2>
 * IP 是共享的：网吧、公司出口、运营商 NAT、游戏加速器都会让大量正常玩家落在同一个地址上。
 * 单凭 IP 永远不足以限功能或封号，最多要求一次人机校验；真正的判定要把 IP
 * 与设备、行为、资源流向放在一起看（由风控服务完成）。
 *
 * <h2>为什么默认值保守</h2>
 * 数据中心段命中的正常玩家（加速器、公司网络）不在少数，默认只升到观察（L1）；
 * 只有「明确是代理出口」才要求挑战。部署方可以按自己的号段库质量调整这张表。
 *
 * <p><b>并发</b>：不可变，可跨线程共享。
 */
public final class IpRiskPolicy {

    /** 默认策略：代理要求挑战，数据中心只观察，保留段也观察。 */
    public static final IpRiskPolicy DEFAULT = new IpRiskPolicy(Map.of(
            IpRangeKind.PUBLIC, RiskLevel.L0_NORMAL,
            IpRangeKind.DATACENTER, RiskLevel.L1_OBSERVE,
            IpRangeKind.PROXY, RiskLevel.L4_CHALLENGE,
            IpRangeKind.RESERVED, RiskLevel.L1_OBSERVE));

    private final Map<IpRangeKind, RiskLevel> levels;

    /**
     * @param levels 类别 → 建议档位；未配置的类别按 {@link RiskLevel#L0_NORMAL}
     */
    public IpRiskPolicy(Map<IpRangeKind, RiskLevel> levels) {
        Map<IpRangeKind, RiskLevel> copy = new EnumMap<>(IpRangeKind.class);
        if (levels != null) {
            levels.forEach((kind, level) -> {
                if (kind != null && level != null) {
                    copy.put(kind, level);
                }
            });
        }
        this.levels = Map.copyOf(copy);
    }

    /**
     * 评估一个地址。
     *
     * @param ranges  号段表
     * @param literal 客户端地址
     * @return 结论；空地址或解析失败时为 {@link IpRisk#clean()}（没有信息就不判断）
     */
    public IpRisk evaluate(IpRanges ranges, String literal) {
        if (ranges == null || literal == null || literal.isBlank()) {
            return IpRisk.clean();
        }
        IpRange hit = ranges.mostSpecific(literal);
        if (hit == null) {
            return IpRisk.clean();
        }
        RiskLevel level = levels.getOrDefault(hit.kind(), RiskLevel.L0_NORMAL);
        return new IpRisk(hit.kind(), level, hit.label(), hit.kind().name().toLowerCase());
    }

    /** 某类别的建议档位。 */
    public RiskLevel levelOf(IpRangeKind kind) {
        return levels.getOrDefault(kind, RiskLevel.L0_NORMAL);
    }
}
