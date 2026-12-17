package com.zyd.game.risk;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * <b>快照文本编解码</b>：把 {@link RiskSnapshot} 与一段纯文本互转。
 *
 * <h2>为什么不用 JSON 库</h2>
 * 游戏服侧没有引入 JSON 依赖，而这段格式完全由本仓库读写，用行格式即可：
 * 无依赖、可读、解码失败时容易定位到行。
 *
 * <h2>格式（每行一条，空行与 {@code #} 开头忽略）</h2>
 * <pre>
 * level=12345:L2_THROTTLE
 * disabled=MAIL,REWARD
 * whitelist=ACCOUNT_ID:42:bench:0:tester:压测500并发
 * </pre>
 * 同一种行可以出现多次（{@code level} / {@code whitelist} 累加，{@code disabled} 合并）。
 *
 * <h2>容错</h2>
 * 单行无法解析时<b>跳过该行并继续</b>：缓存里的脏数据不能把整个快照变成空，
 * 更不能让调用方抛异常（调用方在定时任务里，异常会静默吞掉）。
 */
public final class RiskSnapshotCodec {

    private RiskSnapshotCodec() {
    }

    /** 解码；文本为 {@code null}/空白时返回 {@link RiskSnapshot#EMPTY}。 */
    public static RiskSnapshot decode(String text) {
        if (text == null || text.isBlank()) {
            return RiskSnapshot.EMPTY;
        }
        Map<Long, RiskLevel> levels = new LinkedHashMap<>();
        Set<Feature> disabled = EnumSet.noneOf(Feature.class);
        List<WhitelistEntry> whitelist = new ArrayList<>();
        for (String rawLine : text.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = line.substring(0, eq);
            String value = line.substring(eq + 1);
            try {
                switch (key) {
                    case "level" -> decodeLevel(value, levels);
                    case "disabled" -> decodeDisabled(value, disabled);
                    case "whitelist" -> decodeWhitelist(value, whitelist);
                    default -> {
                        // 未知键：向前兼容，忽略。
                    }
                }
            } catch (RuntimeException e) {
                // 单行脏数据：跳过，保留其余。
            }
        }
        return new RiskSnapshot(levels, disabled, new RiskWhitelist(whitelist));
    }

    /** 编码（运维与用例用；字段顺序固定，便于 diff）。 */
    public static String encode(RiskSnapshot snapshot) {
        StringBuilder out = new StringBuilder();
        snapshot.levels().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> out.append("level=").append(e.getKey()).append(':').append(e.getValue()).append('\n'));
        if (!snapshot.disabledFeatures().isEmpty()) {
            out.append("disabled=");
            snapshot.disabledFeatures().stream().sorted()
                    .forEach(f -> out.append(f).append(','));
            out.setLength(out.length() - 1);
            out.append('\n');
        }
        for (WhitelistEntry entry : snapshot.whitelist().entries()) {
            out.append("whitelist=").append(entry.targetType()).append(':')
                    .append(entry.targetValue()).append(':')
                    .append(entry.environment()).append(':')
                    .append(entry.expireAtMillis()).append(':')
                    .append(entry.operator()).append(':')
                    .append(entry.reason()).append('\n');
        }
        return out.toString();
    }

    private static void decodeLevel(String value, Map<Long, RiskLevel> levels) {
        int colon = value.indexOf(':');
        if (colon <= 0) {
            return;
        }
        levels.put(Long.parseLong(value.substring(0, colon)),
                RiskLevel.valueOf(value.substring(colon + 1)));
    }

    private static void decodeDisabled(String value, Set<Feature> disabled) {
        // 先解析到临时集合再合并：一行里有一个非法名字时，不能只加进去一半。
        Set<Feature> parsed = EnumSet.noneOf(Feature.class);
        for (String name : value.split(",")) {
            if (!name.isBlank()) {
                parsed.add(Feature.valueOf(name.trim()));
            }
        }
        disabled.addAll(parsed);
    }

    private static void decodeWhitelist(String value, List<WhitelistEntry> whitelist) {
        // 原因里允许有冒号，所以只切前 5 段。
        String[] parts = value.split(":", 6);
        if (parts.length < 4) {
            return;
        }
        whitelist.add(new WhitelistEntry(
                WhitelistTargetType.valueOf(parts[0]),
                parts[1],
                parts[2],
                Long.parseLong(parts[3]),
                parts.length > 4 ? parts[4] : "",
                parts.length > 5 ? parts[5] : ""));
    }
}
