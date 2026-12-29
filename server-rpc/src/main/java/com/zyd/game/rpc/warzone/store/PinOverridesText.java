package com.zyd.game.rpc.warzone.store;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.zyd.game.misc.warzone.placement.PinOverride;

/**
 * {@code cross_placement_policy.PinOverrides} 的文本读写（格式见 {@code docs/reference/database/platform-warzone.md} §4.6c）。
 *
 * <p><b>为什么不用 JSON</b>：读侧只需要拆分号、等号、@、减号；为此引入一个 JSON 解析依赖
 * 换不到任何东西，而格式错误在解析时响亮失败，不会静默变成「无指定」。
 *
 * <p><b>为什么格式错误要抛</b>：把一段看不懂的指定当成「没有指定」，会让本该钉在核心节点的
 * 全服唯一域被自动分片摊到多台机器上 —— 那种错误在活动开始前完全看不出来。
 */
public final class PinOverridesText {

    private static final String SEPARATOR = ";";

    private PinOverridesText() {
    }

    /** 解析；空串 / {@code null} 表示没有指定。 */
    public static List<PinOverride> parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<PinOverride> pins = new ArrayList<>();
        for (String segment : raw.split(SEPARATOR)) {
            String text = segment.trim();
            if (text.isEmpty()) {
                continue;
            }
            pins.add(parseOne(text));
        }
        return List.copyOf(pins);
    }

    /** 序列化；空列表返回空串。 */
    public static String format(List<PinOverride> pins) {
        Objects.requireNonNull(pins, "pins");
        StringBuilder text = new StringBuilder();
        for (PinOverride pin : pins) {
            if (text.length() > 0) {
                text.append(SEPARATOR);
            }
            text.append(formatOne(pin));
        }
        return text.toString();
    }

    private static PinOverride parseOne(String text) {
        int equals = text.indexOf('=');
        if (equals <= 0) {
            throw new IllegalArgumentException("PinOverrides 段缺少等号：「" + text + "」"
                    + "（期望 ALL=节点 / GROUP=组号@节点 / ZONE=最小-最大@节点）");
        }
        String kind = text.substring(0, equals).trim();
        String rest = text.substring(equals + 1).trim();
        return switch (kind) {
            case "ALL" -> new PinOverride.AllGroups(requireNode(rest, text));
            case "GROUP" -> {
                int at = rest.indexOf('@');
                if (at <= 0 || at == rest.length() - 1) {
                    throw new IllegalArgumentException("PinOverrides 的 GROUP 段格式应为 组号@节点：「" + text + "」");
                }
                yield new PinOverride.SpecificGroup(parseInt(rest.substring(0, at).trim(), text),
                        requireNode(rest.substring(at + 1), text));
            }
            case "ZONE" -> {
                int at = rest.indexOf('@');
                if (at <= 0 || at == rest.length() - 1) {
                    throw new IllegalArgumentException("PinOverrides 的 ZONE 段格式应为 最小-最大@节点：「" + text + "」");
                }
                String range = rest.substring(0, at).trim();
                int dash = range.indexOf('-');
                if (dash <= 0 || dash == range.length() - 1) {
                    throw new IllegalArgumentException("PinOverrides 的 ZONE 段范围应为 最小-最大：「" + text + "」");
                }
                yield new PinOverride.ZoneRange(parseInt(range.substring(0, dash).trim(), text),
                        parseInt(range.substring(dash + 1).trim(), text), requireNode(rest.substring(at + 1), text));
            }
            default -> throw new IllegalArgumentException("PinOverrides 里不认识的类型「" + kind + "」：" + text
                    + "（合法值只有 ALL / GROUP / ZONE）");
        };
    }

    private static String formatOne(PinOverride pin) {
        if (pin instanceof PinOverride.AllGroups all) {
            return "ALL=" + all.targetNodeId();
        }
        if (pin instanceof PinOverride.SpecificGroup group) {
            return "GROUP=" + group.groupIndex() + "@" + group.targetNodeId();
        }
        PinOverride.ZoneRange range = (PinOverride.ZoneRange) pin;
        return "ZONE=" + range.minZoneId() + "-" + range.maxZoneId() + "@" + range.targetNodeId();
    }

    private static String requireNode(String text, String whole) {
        String node = text.trim();
        if (node.isEmpty()) {
            throw new IllegalArgumentException("PinOverrides 段缺少目标节点：「" + whole + "」");
        }
        return node;
    }

    private static int parseInt(String text, String whole) {
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("PinOverrides 段里的数字不是整数「" + text + "」：" + whole, e);
        }
    }
}
