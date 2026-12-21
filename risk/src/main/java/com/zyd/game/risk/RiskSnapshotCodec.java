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
 * entity=a:9001:L4_CHALLENGE
 * disabled=MAIL,REWARD
 * whitelist=ACCOUNT_ID:42:bench:0:tester:压测500并发
 * </pre>
 * 同一种行可以出现多次（{@code level} / {@code entity} / {@code whitelist} 累加，{@code disabled} 合并）。
 *
 * <h2>v1 / v2 兼容</h2>
 * {@code entity} 行是 v2 新增；没有 entity 行时编码结果与 v1 完全相同。
 * 解码同时接受 v1 与 v2：旧进程不认识 {@code entity} 行会按“未知键”忽略，
 * 新进程读旧文本时实体表为空。滚动发布期间两个方向都安全。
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
        Map<EntityKey, RiskLevel> entityLevels = new LinkedHashMap<>();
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
                    case "entity" -> decodeEntity(value, entityLevels);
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
        return new RiskSnapshot(levels, disabled, new RiskWhitelist(whitelist), entityLevels);
    }

    /** 编码（运维与用例用；字段顺序固定，便于 diff）。无实体档位时输出与 v1 完全一致。 */
    public static String encode(RiskSnapshot snapshot) {
        StringBuilder out = new StringBuilder();
        snapshot.levels().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> out.append("level=").append(e.getKey()).append(':').append(e.getValue()).append('\n'));
        snapshot.entityLevels().entrySet().stream()
                .sorted(Map.Entry.comparingByKey(
                        java.util.Comparator.comparing(EntityKey::type).thenComparing(EntityKey::id)))
                .forEach(e -> out.append("entity=").append(e.getKey().type()).append(':')
                        .append(e.getKey().id()).append(':').append(e.getValue()).append('\n'));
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

    private static void decodeEntity(String value, Map<EntityKey, RiskLevel> entityLevels) {
        // type:id:LEVEL；type 与 id 都不含冒号，LEVEL 是枚举名。
        String[] parts = value.split(":", 3);
        if (parts.length < 3 || parts[0].isBlank() || parts[1].isBlank()) {
            return;
        }
        entityLevels.put(new EntityKey(parts[0], parts[1]), RiskLevel.valueOf(parts[2]));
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
