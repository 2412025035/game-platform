package com.zyd.game.gameserver.risk;

import java.util.Set;

import com.zyd.game.gameserver.user.User;
import com.zyd.game.risk.CommandType;
import com.zyd.game.risk.Feature;
import com.zyd.game.risk.RiskLevel;

/**
 * <b>模块入口的门禁辅助</b>：业务入口（如邮箱领取）调一次即可。
 *
 * <h2>为什么入口还要判一次，明明守卫已经拦了</h2>
 * 守卫是兜底：它只能静默丢弃请求。业务入口能回正确的错误码与提示，
 * 也能在「守卫漏判」时仍然保护住最值钱的操作。两层判断都便宜，不冲突。
 *
 * <h2>读什么</h2>
 * 档位与禁用模块都来自 {@link RiskRuntime} 的不可变快照：一次 volatile 读 + 集合判断。
 */
public final class RiskFeatureGate {

    private RiskFeatureGate() {
    }

    /**
     * 该玩家当前能否使用某模块。
     *
     * @param user    玩家（{@code null} 视为放行，调用方本身会先判登录）
     * @param feature 模块；{@code null} 视为放行
     * @return {@code true} 可用
     */
    public static boolean allows(User user, Feature feature) {
        if (user == null || feature == null) {
            return true;
        }
        try {
            if (RiskRuntime.disabledFeatures().contains(feature)) {
                return false;
            }
            // 各模块都属于「价值变动」，统一按 VALUE 的档位策略（L3 起门禁）。
            return RiskGate.allows(RiskRuntime.levelOf(user.getId()), CommandType.VALUE);
        } catch (RuntimeException e) {
            return true; // fail-open
        }
    }

    /** 该玩家当前是否处于至少某档位（给需要按档位回不同提示的入口用）。 */
    public static RiskLevel levelOf(User user) {
        if (user == null) {
            return RiskLevel.L0_NORMAL;
        }
        try {
            return RiskRuntime.levelOf(user.getId());
        } catch (RuntimeException e) {
            return RiskLevel.L0_NORMAL;
        }
    }

    /** 当前被禁用的模块（运维接口展示用）。 */
    public static Set<Feature> disabled() {
        return RiskRuntime.disabledFeatures();
    }
}
