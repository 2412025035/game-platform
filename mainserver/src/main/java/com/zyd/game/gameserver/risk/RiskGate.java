package com.zyd.game.gameserver.risk;

import java.util.Collections;
import java.util.Set;
import com.zyd.game.risk.CommandType;
import com.zyd.game.risk.Feature;
import com.zyd.game.risk.RiskLevel;
import com.zyd.game.risk.ThrottleService;

/**
 * <b>门禁判定</b>：给定风险档位、指令类型与所属模块，判断「能否执行」与「是否限频」。
 *
 * <h2>为什么是纯函数</h2>
 * 它跑在每条指令的入口上，必须无锁、无分配、无 IO。输入只有小枚举、整数档位和一个小集合，
 * 输出是布尔。所有策略都是静态表，不读配置、不调服务。
 *
 * <h2>fail-open</h2>
 * 未知输入（{@code null}）一律放行：风控是附加保护，不能因为自身缺数据让玩家不能操作。
 */
public final class RiskGate {

    private RiskGate() {
    }

    /**
     * 该指令在当前档位下是否允许执行（按风险档位的功能门禁）。
     *
     * @param level 当前风险档位（{@code null} 视为正常）
     * @param type  指令类型（{@code null} 视为放行）
     * @return {@code true} 放行；{@code false} 应拒绝并回风控错误码
     */
    public static boolean allows(RiskLevel level, CommandType type) {
        if (level == null || type == null) {
            return true;
        }
        return switch (type.gatePolicy()) {
            case NEVER -> true;
            case GATE_AT_RESTRICT -> level.ordinal() < RiskLevel.L3_RESTRICT_FEATURE.ordinal();
            case GATE_AT_CHALLENGE -> level.ordinal() < RiskLevel.L4_CHALLENGE.ordinal();
        };
    }

    /**
     * 该指令所属模块是否全部可用（模块级禁用）。
     *
     * @param features 指令所属模块（可空）
     * @param disabled 当前被禁用的模块（可空）
     * @return {@code true} 表示没有命中任何被禁模块
     */
    public static boolean featuresAllowed(Set<Feature> features, Set<Feature> disabled) {
        if (features == null || features.isEmpty() || disabled == null || disabled.isEmpty()) {
            return true;
        }
        return Collections.disjoint(features, disabled);
    }

    /**
     * 该指令在当前档位下是否应走限频（L2 起）。
     *
     * @param level 当前风险档位（{@code null} 视为正常）
     * @param type  指令类型（{@code null} 视为不限频）
     * @return {@code true} 表示应交给 {@link ThrottleService} 判断令牌
     */
    public static boolean shouldThrottle(RiskLevel level, CommandType type) {
        if (level == null || type == null) {
            return false;
        }
        return type.throttled() && level.atLeastThrottle();
    }
}
