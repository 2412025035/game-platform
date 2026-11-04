package com.zyd.game.windowbench.fleet.cmd;

import com.zyd.game.windowbench.Options;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * XML 属性的读取与校验（内部实现）。
 *
 * <h2>为什么要有 {@link #rejectUnknown}</h2>
 * XML 属性写错一个字母（{@code retryon} 写成 {@code retryOn} 之外的形式、{@code expectValue}
 * 写成 {@code expectVal}）在没有校验时<b>完全静默</b>：那一行照旧执行，只是行为不是作者想要的。
 * 现象是"脚本跑通了但压的不是我以为的东西"，而报告上一切正常 —— 这正是最难查的一类问题。
 * 所以每个原语都把自己认识的属性名报上来，多出来的直接报错并列出可用项。
 *
 * <h2>数值/列表的解析口径</h2>
 * 与命令行选项保持同一套（复用 {@link Options}），否则同一个值在 {@code --burst=10}
 * 与 {@code burst="10"} 两处的解释可能不同，而两处都会"看起来能用"。
 */
final class Attrs {

    private Attrs() {
    }

    /**
     * 取必填属性。
     *
     * @param owner 出错时用于定位的元素名（例如 {@code <send>}）
     */
    static String require(Map<String, String> attributes, String key, String owner) {
        String value = attributes.get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(owner + " 缺少必填属性 " + key
                    + "；本元素收到的是 " + describe(attributes));
        }
        return value.trim();
    }

    /** 取可选属性。 */
    static String optional(Map<String, String> attributes, String key, String defaultValue) {
        String value = attributes.get(key);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }

    /** 取可选整数属性（复用命令行那套解析，缺省或空串用默认值）。 */
    static int intOf(Map<String, String> attributes, String key, int defaultValue) {
        return Options.intOf(attributes, key, defaultValue);
    }

    /** 取可选长整数属性。 */
    static long longOf(Map<String, String> attributes, String key, long defaultValue) {
        return Options.longOf(attributes, key, defaultValue);
    }

    /**
     * 取可选布尔属性。
     * <p>
     * 只认 {@code true}/{@code false}（不区分大小写）：写成 {@code yes} 直接报错，
     * 而不是静默当 false —— "我明明写了 true"是最容易被静默吃掉的一类输入。
     */
    static boolean boolOf(Map<String, String> attributes, String key, boolean defaultValue, String owner) {
        String raw = optional(attributes, key, null);
        if (raw == null) {
            return defaultValue;
        }
        if ("true".equalsIgnoreCase(raw)) {
            return true;
        }
        if ("false".equalsIgnoreCase(raw)) {
            return false;
        }
        throw new IllegalArgumentException(owner + " 的 " + key + " 只接受 true/false，实际是 '" + raw + "'");
    }

    /** 逗号分隔的整数列表；空串得到空列表。 */
    static List<Integer> intCsv(Map<String, String> attributes, String key) {
        String raw = optional(attributes, key, null);
        if (raw == null) {
            return List.of();
        }
        List<Integer> out = new ArrayList<>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            try {
                out.add(Integer.valueOf(trimmed));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(key + " 里不是整数: '" + trimmed + "'", e);
            }
        }
        return List.copyOf(out);
    }

    /** 逗号分隔的字符串列表；空串得到空列表。 */
    static List<String> csv(Map<String, String> attributes, String key) {
        String raw = optional(attributes, key, null);
        if (raw == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return List.copyOf(out);
    }

    /**
     * 校验属性名：出现不认识的属性就报错。
     *
     * @param known 本元素认识的属性名
     */
    static void rejectUnknown(Map<String, String> attributes, String owner, Set<String> known) {
        List<String> unknown = new ArrayList<>();
        for (String key : attributes.keySet()) {
            if (!known.contains(key)) {
                unknown.add(key);
            }
        }
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException(owner + " 不认识的属性 " + unknown
                    + "；本元素可用: " + new java.util.TreeSet<>(known));
        }
    }

    /**
     * 校验"不允许带子元素"。
     * <p>
     * 少了这一条，{@code <sleep millis="100"><send .../></sleep>} 会被静默接受、
     * 子元素被丢掉 —— 现象是"我明明写了那条请求但报告里没有它"。
     */
    static void rejectChildren(Node node, String owner) {
        if (!node.children().isEmpty()) {
            throw new IllegalArgumentException(owner + " 不接受子元素，实际有 "
                    + node.children().size() + " 个（"
                    + node.children().stream().map(Node::name).distinct().toList() + "）");
        }
    }

    private static String describe(Map<String, String> attributes) {
        if (attributes.isEmpty()) {
            return "(没有属性)";
        }
        Map<String, String> sorted = new LinkedHashMap<>();
        new java.util.TreeMap<>(attributes).forEach(sorted::put);
        return sorted.toString();
    }
}
