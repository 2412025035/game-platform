package com.zyd.game.gm.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * {@code .jsonl} 规则的严格解析与确定性导出。
 *
 * <p>这些断言守的是「导入不会悄悄改变审批边界」：未知字段、缺字段、类型错误、
 * 重复规则都必须拒绝并指出行号，而不是被忽略。
 */
class GmApprovalRuleJsonlTest {

    @Test
    void parsesValidLinesInOrder() {
        List<GmApprovalRule.Draft> drafts = GmApprovalRuleJsonl.parse("""
                {"itemType":"currency","defineId":null,"amountAtLeast":1000,"alwaysApprove":false,"enabled":true}

                {"itemType":null,"defineId":9001,"amountAtLeast":null,"alwaysApprove":true,"enabled":false}
                """);

        assertEquals(2, drafts.size(), "空行跳过，其余按顺序");
        assertEquals("currency", drafts.get(0).itemType());
        assertEquals(1000L, drafts.get(0).amountAtLeast());
        assertEquals(9001, drafts.get(1).defineId());
        assertTrue(drafts.get(1).alwaysApprove());
    }

    @Test
    void unknownFieldIsRejectedWithLineNumber() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> GmApprovalRuleJsonl.parse(
                        "{\"itemType\":\"currency\",\"defineId\":null,\"amountAtLeast\":1,"
                                + "\"alwaysApprove\":false,\"enabled\":true,\"typo\":1}\n"));

        assertTrue(error.getMessage().contains("第 1 行"), error.getMessage());
        assertTrue(error.getMessage().contains("typo"), error.getMessage());
    }

    @Test
    void missingFieldIsRejected() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> GmApprovalRuleJsonl.parse("{\"itemType\":\"currency\",\"defineId\":null,"
                        + "\"amountAtLeast\":1,\"alwaysApprove\":false}\n"));

        assertTrue(error.getMessage().contains("enabled"), error.getMessage());
    }

    @Test
    void wrongTypeIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> GmApprovalRuleJsonl.parse(
                "{\"itemType\":\"currency\",\"defineId\":null,\"amountAtLeast\":\"1000\","
                        + "\"alwaysApprove\":false,\"enabled\":true}\n"));
    }

    @Test
    void duplicateRuleIsRejected() {
        String line = "{\"itemType\":\"currency\",\"defineId\":null,\"amountAtLeast\":1000,"
                + "\"alwaysApprove\":false,\"enabled\":true}";
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> GmApprovalRuleJsonl.parse(line + "\n" + line + "\n"));

        assertTrue(error.getMessage().contains("第 2 行"), error.getMessage());
        assertTrue(error.getMessage().contains("重复"), error.getMessage());
    }

    @Test
    void ruleWithNoCriterionIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> GmApprovalRuleJsonl.parse(
                "{\"itemType\":\"currency\",\"defineId\":null,\"amountAtLeast\":null,"
                        + "\"alwaysApprove\":false,\"enabled\":true}\n"));
    }

    @Test
    void exportIsDeterministicAndRoundTrips() {
        List<GmApprovalRule> rules = List.of(
                new GmApprovalRule(1, "currency", null, 1000L, false, true),
                new GmApprovalRule(2, null, 9001, null, true, false));

        String text = GmApprovalRuleJsonl.write(rules);

        assertEquals(text, GmApprovalRuleJsonl.write(rules), "同一份规则永远得到同一份文本");
        List<GmApprovalRule.Draft> back = GmApprovalRuleJsonl.parse(text);
        assertEquals(2, back.size());
        assertEquals("currency", back.get(0).itemType());
        assertEquals(1000L, back.get(0).amountAtLeast());
        assertEquals(9001, back.get(1).defineId());
    }

    @Test
    void emptyRuleSetExportsNothing() {
        assertEquals("", GmApprovalRuleJsonl.write(List.of()));
        assertTrue(GmApprovalRuleJsonl.parse("").isEmpty());
    }
}
