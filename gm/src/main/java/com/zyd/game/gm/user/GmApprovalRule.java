package com.zyd.game.gm.user;

/**
 * <b>一条审批阈值规则</b>（{@code platform_gm.gm_approval_rule} 的一行）。
 *
 * <p>匹配语义在 {@link GmApprovalDecider}：最具体的一条生效
 * （定义 id 优先于种类，种类优先于通配）。
 *
 * <p>{@code amountAtLeast} 与 {@code alwaysApprove} 至少有一个有效：
 * 两者都为空的规则永远不会命中，属于配置错误，在加载期就拒绝。
 *
 * @param ruleId        规则 id（库里自增；快照里原样保留，便于事后回溯）
 * @param itemType      物品种类；{@code null} = 任意种类
 * @param defineId      定义 id；{@code null} = 任意定义
 * @param amountAtLeast 单项数量达到该值即需审批；{@code null} = 不看数量
 * @param alwaysApprove 无论数量都要审批
 * @param enabled       是否启用
 */
public record GmApprovalRule(long ruleId, String itemType, Integer defineId, Long amountAtLeast,
                             boolean alwaysApprove, boolean enabled) {

    public GmApprovalRule {
        if (ruleId <= 0) {
            throw new IllegalArgumentException("ruleId 必须为正：" + ruleId);
        }
        if (itemType != null && !itemType.matches("[a-z][a-z0-9_]{0,15}")) {
            throw new IllegalArgumentException("itemType 形态非法（需要 [a-z][a-z0-9_]*）：" + itemType);
        }
        if (defineId != null && defineId <= 0) {
            throw new IllegalArgumentException("defineId 必须为正：" + defineId);
        }
        if (amountAtLeast != null && amountAtLeast <= 0) {
            throw new IllegalArgumentException("amountAtLeast 必须为正：" + amountAtLeast);
        }
        if (!alwaysApprove && amountAtLeast == null) {
            throw new IllegalArgumentException("规则 " + ruleId
                    + " 既没有数量阈值也不是「总是审批」：它永远不会命中");
        }
    }

    /**
     * 特异性：定义 id 与种类都指定 = 3；只指定定义 id = 2；只指定种类 = 1；通配 = 0。
     * 数字越大越优先。
     */
    public int specificity() {
        int score = 0;
        if (itemType != null) {
            score += 1;
        }
        if (defineId != null) {
            score += 2;
        }
        return score;
    }

    /** 一条待写入的规则（还没有库分配的 id）。 */
    public record Draft(String itemType, Integer defineId, Long amountAtLeast, boolean alwaysApprove,
                        boolean enabled) {

        public Draft {
            if (itemType != null && !itemType.matches("[a-z][a-z0-9_]{0,15}")) {
                throw new IllegalArgumentException("itemType 形态非法（需要 [a-z][a-z0-9_]*）：" + itemType);
            }
            if (defineId != null && defineId <= 0) {
                throw new IllegalArgumentException("defineId 必须为正：" + defineId);
            }
            if (amountAtLeast != null && amountAtLeast <= 0) {
                throw new IllegalArgumentException("amountAtLeast 必须为正：" + amountAtLeast);
            }
            if (!alwaysApprove && amountAtLeast == null) {
                throw new IllegalArgumentException("规则既没有数量阈值也不是「总是审批」：它永远不会命中");
            }
        }
    }

    /** 这条规则是否适用于某项物品（只看匹配，不看数量）。 */
    public boolean matches(String type, int itemDefineId) {
        return (itemType == null || itemType.equals(type))
                && (defineId == null || defineId == itemDefineId);
    }

    /** 供快照使用的一行文本（字段顺序固定，便于比对）。 */
    public String toSnapshotText() {
        return "rule " + ruleId
                + " type=" + (itemType == null ? "*" : itemType)
                + " define=" + (defineId == null ? "*" : defineId)
                + " amount>=" + (amountAtLeast == null ? "-" : amountAtLeast)
                + " always=" + alwaysApprove
                + " enabled=" + enabled;
    }
}
