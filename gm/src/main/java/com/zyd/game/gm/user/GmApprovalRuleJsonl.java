package com.zyd.game.gm.user;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * <b>审批规则的 {@code .jsonl} 编解码</b>（一行一个 JSON 对象，与 {@code docs/reference/config-strategy.md} 的约定一致）。
 *
 * <p><b>严格解析</b>：未知字段、缺字段、类型错误、重复规则都拒绝，并指出<b>行号</b>。
 * 规则表决定「哪些操作要双人」，宽松解析（例如忽略拼错的键）会把一条限制静默变成
 * 「没有这条规则」—— 那正是最危险的失败方向。
 *
 * <p>字段（全部必填，可空的两个写 {@code null}）：
 * <pre>{@code
 * {"itemType":"currency","defineId":null,"amountAtLeast":1000,"alwaysApprove":false,"enabled":true}
 * }</pre>
 *
 * <p>导出是确定性的：字段顺序固定、空行跳过，同一份规则永远得到同一份文本，
 * 便于 diff 与备份比对。
 *
 * <p><b>并发</b>：无状态，可并发调用。
 */
public final class GmApprovalRuleJsonl {

    /** 行数上限：规则是小配置，超过这个量说明文件不对（例如误传了别的产物）。 */
    public static final int MAX_LINES = 10_000;

    private static final Set<String> FIELDS = Set.of("itemType", "defineId", "amountAtLeast",
            "alwaysApprove", "enabled");

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private GmApprovalRuleJsonl() {
    }

    /**
     * 解析整份文件。
     *
     * @param text 文件内容（UTF-8 已解码）
     * @return 规则草稿（保持文件顺序）
     * @throws IllegalArgumentException 任一行不合法；消息里带行号与原因
     */
    public static List<GmApprovalRule.Draft> parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("规则文件内容为空");
        }
        List<GmApprovalRule.Draft> drafts = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String[] lines = text.split("\r?\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) {
                continue;
            }
            int lineNo = i + 1;
            if (drafts.size() >= MAX_LINES) {
                throw new IllegalArgumentException("第 " + lineNo + " 行：规则行数超过上限 " + MAX_LINES);
            }
            drafts.add(parseLine(line, lineNo, seen));
        }
        return List.copyOf(drafts);
    }

    private static GmApprovalRule.Draft parseLine(String line, int lineNo, Set<String> seen) {
        JsonNode node;
        try {
            node = JSON.readTree(line);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("第 " + lineNo + " 行不是合法 JSON：" + e.getMessage());
        }
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("第 " + lineNo + " 行必须是 JSON 对象");
        }
        Set<String> present = new HashSet<>();
        node.propertyNames().forEach(present::add);
        for (String name : present) {
            if (!FIELDS.contains(name)) {
                throw new IllegalArgumentException("第 " + lineNo + " 行有未知字段「" + name + "」"
                        + "（允许：" + FIELDS + "）");
            }
        }
        for (String name : FIELDS) {
            if (!present.contains(name)) {
                throw new IllegalArgumentException("第 " + lineNo + " 行缺少字段「" + name + "」");
            }
        }
        String itemType = textOrNull(node.get("itemType"), "itemType", lineNo);
        Integer defineId = intOrNull(node.get("defineId"), "defineId", lineNo);
        Long amountAtLeast = longOrNull(node.get("amountAtLeast"), "amountAtLeast", lineNo);
        boolean alwaysApprove = booleanOf(node.get("alwaysApprove"), "alwaysApprove", lineNo);
        boolean enabled = booleanOf(node.get("enabled"), "enabled", lineNo);
        GmApprovalRule.Draft draft;
        try {
            draft = new GmApprovalRule.Draft(itemType, defineId, amountAtLeast, alwaysApprove, enabled);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("第 " + lineNo + " 行：" + e.getMessage());
        }
        String key = key(draft.itemType(), draft.defineId(), draft.amountAtLeast(),
                draft.alwaysApprove(), draft.enabled());
        if (!seen.add(key)) {
            throw new IllegalArgumentException("第 " + lineNo + " 行与前面的规则重复：" + key);
        }
        return draft;
    }

    /** 序列化为 {@code .jsonl}（每行一个对象，末尾带换行；空规则集得到空串）。 */
    public static String write(List<GmApprovalRule> rules) {
        StringBuilder out = new StringBuilder(rules.size() * 96);
        for (GmApprovalRule rule : rules) {
            out.append("{\"itemType\":").append(rule.itemType() == null ? "null"
                            : '"' + rule.itemType() + '"')
                    .append(",\"defineId\":").append(rule.defineId() == null ? "null" : rule.defineId())
                    .append(",\"amountAtLeast\":").append(rule.amountAtLeast() == null ? "null"
                            : rule.amountAtLeast())
                    .append(",\"alwaysApprove\":").append(rule.alwaysApprove())
                    .append(",\"enabled\":").append(rule.enabled())
                    .append("}\n");
        }
        return out.toString();
    }

    private static String key(String itemType, Integer defineId, Long amountAtLeast,
                              boolean alwaysApprove, boolean enabled) {
        return "type=" + itemType + " define=" + defineId + " amount>=" + amountAtLeast
                + " always=" + alwaysApprove + " enabled=" + enabled;
    }

    private static String textOrNull(JsonNode node, String field, int lineNo) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw new IllegalArgumentException("第 " + lineNo + " 行字段「" + field + "」必须是字符串或 null");
        }
        return node.asText();
    }

    private static Integer intOrNull(JsonNode node, String field, int lineNo) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isIntegralNumber() || !node.canConvertToInt()) {
            throw new IllegalArgumentException("第 " + lineNo + " 行字段「" + field + "」必须是整数或 null");
        }
        return node.asInt();
    }

    private static Long longOrNull(JsonNode node, String field, int lineNo) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isIntegralNumber() || !node.canConvertToLong()) {
            throw new IllegalArgumentException("第 " + lineNo + " 行字段「" + field + "」必须是整数或 null");
        }
        return node.asLong();
    }

    private static boolean booleanOf(JsonNode node, String field, int lineNo) {
        if (node == null || !node.isBoolean()) {
            throw new IllegalArgumentException("第 " + lineNo + " 行字段「" + field + "」必须是布尔值");
        }
        return node.asBoolean();
    }
}
