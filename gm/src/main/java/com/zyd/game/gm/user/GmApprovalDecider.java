package com.zyd.game.gm.user;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * <b>审批判定器</b>：给定当前规则与一条命令，判断它是否需要第二人审批。
 *
 * <h2>为什么单独成类</h2>
 * 这是「哪些操作要双人」的安全策略，错了的表现是「本该审批的悄悄直接发了」。
 * 做成纯函数（不碰库、不碰时钟）才能对每条规则分支做 1:1 敏感性验证。
 *
 * <h2>匹配语义</h2>
 * <ol>
 *   <li>只看启用的规则；对每一项物品，取<b>最具体</b>的命中规则
 *       （定义 id + 种类 &gt; 定义 id &gt; 种类 &gt; 通配）为准；</li>
 *   <li>同一具体度有多条时，只要<b>任意一条</b>要求审批就审批（保守方向：宁可多审）；</li>
 *   <li>命中的规则若「总是审批」，或该项数量 ≥ 其数量阈值，则需要审批；</li>
 *   <li>没有任何规则匹配该项时，用 {@code defaultRequire}；</li>
 *   <li>任意一项需要审批，整条命令就需要审批。</li>
 * </ol>
 *
 * <h2>快照</h2>
 * {@link Decision#ruleSnapshot()} 记录命中规则的完整内容（或默认值），
 * 在受理时写进审批记录：规则表之后被改，也能回答「当时为什么这条命令免审批 / 要审批」。
 *
 * <p><b>并发</b>：不可变入参，无状态，可并发调用。
 */
public final class GmApprovalDecider {

    /** 快照文本的长度上限（与 {@code gm_item_approval.RuleSnapshot} 的列宽一致）。 */
    public static final int MAX_SNAPSHOT_CHARS = 1024;

    private final List<GmApprovalRule> rules;

    private final boolean defaultRequire;

    /**
     * @param rules          全部规则（含停用的；判定时过滤）
     * @param defaultRequire 没有任何规则匹配时是否要求审批
     */
    public GmApprovalDecider(List<GmApprovalRule> rules, boolean defaultRequire) {
        this.rules = List.copyOf(Objects.requireNonNull(rules, "rules"));
        this.defaultRequire = defaultRequire;
    }

    /**
     * 判定一条命令。
     *
     * @param items 规范化后的物品行（{@link GmItemCommand#items()}）
     * @return 是否需审批 + 命中的规则快照
     */
    public Decision decide(List<GmItemCommand.Row> items) {
        if (items == null || items.isEmpty()) {
            throw new IllegalArgumentException("items 不能为空");
        }
        boolean require = false;
        List<String> evidence = new ArrayList<>();
        boolean defaultRecorded = false;
        for (GmItemCommand.Row item : items) {
            List<GmApprovalRule> candidates = mostSpecificMatches(item);
            if (candidates.isEmpty()) {
                if (defaultRequire) {
                    require = true;
                    if (!defaultRecorded) {
                        defaultRecorded = true;
                        evidence.add("default require=true（没有规则匹配 " + item.type() + ":"
                                + item.defineId() + "）");
                    }
                }
                continue;
            }
            boolean hit = false;
            for (GmApprovalRule rule : candidates) {
                boolean matched = rule.alwaysApprove()
                        || (rule.amountAtLeast() != null && item.amount() >= rule.amountAtLeast());
                hit |= matched;
                if (matched) {
                    evidence.add(rule.toSnapshotText() + " item=" + item.type() + ":"
                            + item.defineId() + "x" + item.amount());
                } else {
                    evidence.add(rule.toSnapshotText() + "（未达阈值）");
                }
            }
            require |= hit;
        }
        return new Decision(require, truncate(String.join("; ", evidence)));
    }

    /** 默认是否要求审批（供页面提示）。 */
    public boolean defaultRequire() {
        return defaultRequire;
    }

    private List<GmApprovalRule> mostSpecificMatches(GmItemCommand.Row item) {
        List<GmApprovalRule> best = new ArrayList<>();
        int specificity = -1;
        for (GmApprovalRule rule : rules) {
            if (!rule.enabled() || !rule.matches(item.type(), item.defineId())) {
                continue;
            }
            if (rule.specificity() > specificity) {
                specificity = rule.specificity();
                best.clear();
            }
            if (rule.specificity() == specificity) {
                best.add(rule);
            }
        }
        return best;
    }

    private static String truncate(String value) {
        if (value.length() <= MAX_SNAPSHOT_CHARS) {
            return value;
        }
        return value.substring(0, MAX_SNAPSHOT_CHARS - 12) + "...[截断]";
    }

    /**
     * 判定结果。
     *
     * @param requireApproval 是否需要第二人审批
     * @param ruleSnapshot    命中规则的完整内容（或默认值说明）；写进审批记录
     */
    public record Decision(boolean requireApproval, String ruleSnapshot) {
    }
}
