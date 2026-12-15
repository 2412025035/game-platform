package com.zyd.game.gm.user;

import static com.zyd.game.gm.user.GmItemCommandTestSupport.row;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 审批判定器的 1:1 分支验证：每条规则形态都要有「命中 / 不命中」两侧。
 *
 * <p>这些断言守的是「哪些操作要双人」。错了的表现是「本该审批的悄悄直接发了」，
 * 所以每个分支都要有正反例，而不是只测一个综合场景。
 */
class GmApprovalDeciderTest {

    private static GmApprovalRule rule(long id, String type, Integer defineId, Long amountAtLeast,
                                       boolean alwaysApprove, boolean enabled) {
        return new GmApprovalRule(id, type, defineId, amountAtLeast, alwaysApprove, enabled);
    }

    private static GmApprovalDecider.Decision decide(boolean defaultRequire, List<GmApprovalRule> rules,
                                                     GmItemCommand.Row... items) {
        return new GmApprovalDecider(rules, defaultRequire).decide(List.of(items));
    }

    @Test
    void emptyRulesFollowDefault() {
        assertTrue(decide(true, List.of(), row("currency", 1, 1)).requireApproval());
        assertFalse(decide(false, List.of(), row("currency", 1, 1)).requireApproval());
    }

    @Test
    void amountThresholdIsInclusive() {
        List<GmApprovalRule> rules = List.of(rule(1, "currency", null, 1000L, false, true));

        assertFalse(decide(false, rules, row("currency", 1, 999)).requireApproval(), "未达阈值");
        assertTrue(decide(false, rules, row("currency", 1, 1000)).requireApproval(), "达到阈值即审批");
        assertTrue(decide(false, rules, row("currency", 1, 1001)).requireApproval());
    }

    @Test
    void alwaysApproveIgnoresAmount() {
        List<GmApprovalRule> rules = List.of(rule(1, "prop", 9001, null, true, true));

        assertTrue(decide(false, rules, row("prop", 9001, 1)).requireApproval());
        assertFalse(decide(false, rules, row("prop", 9002, 1)).requireApproval(), "别的定义不命中");
        assertFalse(decide(false, rules, row("currency", 9001, 1)).requireApproval(), "别的种类不命中");
    }

    @Test
    void mostSpecificRuleWins() {
        // 通配要求审批，但更具体的 currency 规则不要求 → 以更具体的为准（放宽也必须显式写在具体规则上）。
        List<GmApprovalRule> rules = List.of(
                rule(1, null, null, null, true, true),
                rule(2, "currency", null, 10_000L, false, true));

        assertFalse(decide(false, rules, row("currency", 1, 500)).requireApproval(),
                "更具体的 currency 规则生效：500 < 10000");
        assertTrue(decide(false, rules, row("currency", 1, 10_000)).requireApproval());
        assertTrue(decide(false, rules, row("prop", 1, 1)).requireApproval(),
                "没有更具体规则时回到通配（总是审批）");
    }

    @Test
    void defineRuleBeatsTypeRule() {
        List<GmApprovalRule> rules = List.of(
                rule(1, "currency", null, null, true, true),
                rule(2, "currency", 7, 1_000_000L, false, true));

        assertFalse(decide(false, rules, row("currency", 7, 10)).requireApproval(),
                "定义 id 比种类更具体");
        assertTrue(decide(false, rules, row("currency", 8, 10)).requireApproval(),
                "别的定义回到种类规则");
    }

    @Test
    void sameSpecificityIsConservative() {
        // 同一具体度的两条规则：一条要求、一条不要求 → 要求审批（宁可多审）。
        List<GmApprovalRule> rules = List.of(
                rule(1, "currency", null, 10_000L, false, true),
                rule(2, "currency", null, null, true, true));

        assertTrue(decide(false, rules, row("currency", 1, 1)).requireApproval());
    }

    @Test
    void disabledRuleIsIgnored() {
        List<GmApprovalRule> rules = List.of(rule(1, "currency", null, null, true, false));

        assertFalse(decide(false, rules, row("currency", 1, 1)).requireApproval());
    }

    @Test
    void anyItemTriggersWholeCommand() {
        List<GmApprovalRule> rules = List.of(rule(1, "prop", 9001, null, true, true));

        assertTrue(decide(false, rules, row("currency", 1, 1), row("prop", 9001, 1)).requireApproval(),
                "一项需要审批，整条命令就需要");
    }

    @Test
    void snapshotRecordsMatchedRuleContent() {
        List<GmApprovalRule> rules = List.of(rule(42, "currency", null, 1000L, false, true));

        GmApprovalDecider.Decision decision = decide(false, rules, row("currency", 1, 5000));

        assertTrue(decision.ruleSnapshot().contains("rule 42"), decision.ruleSnapshot());
        assertTrue(decision.ruleSnapshot().contains("amount>=1000"), decision.ruleSnapshot());
        assertTrue(decision.ruleSnapshot().contains("currency:1x5000"), decision.ruleSnapshot());
    }

    @Test
    void snapshotRecordsDefaultWhenNoRuleMatches() {
        GmApprovalDecider.Decision decision = decide(true, List.of(), row("currency", 1, 1));

        assertTrue(decision.ruleSnapshot().contains("default require=true"), decision.ruleSnapshot());
    }

    @Test
    void snapshotIsBounded() {
        List<GmApprovalRule> rules = List.of(rule(1, null, null, null, true, true));
        GmItemCommand.Row[] items = new GmItemCommand.Row[GmItemCommand.MAX_ITEMS];
        for (int i = 0; i < items.length; i++) {
            items[i] = row("currency", i + 1, 1);
        }

        GmApprovalDecider.Decision decision = decide(false, rules, items);

        assertTrue(decision.ruleSnapshot().length() <= GmApprovalDecider.MAX_SNAPSHOT_CHARS);
        assertTrue(decision.ruleSnapshot().endsWith("[截断]"), "超限时要标记被截断");
    }

    @Test
    void ruleWithNoCriterionIsRejectedAtConstruction() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> rule(1, "currency", null, null, false, true));
    }

    @Test
    void defaultRequireIsExposed() {
        assertEquals(true, new GmApprovalDecider(List.of(), true).defaultRequire());
        assertEquals(false, new GmApprovalDecider(List.of(), false).defaultRequire());
    }
}
