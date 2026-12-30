package com.zyd.game.risk;

import java.util.ArrayList;
import java.util.Comparator;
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
 * entity=u:12345:L2_THROTTLE
 * entity=a:9001:L4_CHALLENGE
 * disabled=MAIL,REWARD
 * whitelist=ACCOUNT_ID:42:bench:0:tester:压测500并发
 * </pre>
 * 同一种行可以出现多次（{@code entity} / {@code whitelist} 累加，{@code disabled} 合并）。
 * 玩家维度就是 {@code entity=u:<userId>:<LEVEL>}，不再单独写 v1 的 {@code level=} 行。
 *
 * <h2>兼容口径</h2>
 * 只有这一种文本格式：{@code entity=} 行是唯一档位来源。v1 的 {@code level=} 行已删除
 * （不写也不读——旧 key 经一次全量刷新为当前格式后即可直接切换；旧文本里残留的 {@code level=} 行按未知键忽略）。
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
                    case "entity" -> decodeEntity(value, entityLevels);
                    case "disabled" -> decodeDisabled(value, disabled);
                    case "whitelist" -> decodeWhitelist(value, whitelist);
                    default -> {
                        // 未知键（含已删除的 v1 "level" 行）：忽略。
                    }
                }
            } catch (RuntimeException e) {
                // 单行脏数据：跳过，保留其余。
            }
        }
        return new RiskSnapshot(disabled, new RiskWhitelist(whitelist), entityLevels);
    }

    /** 编码（运维与用例用；字段顺序固定：entity 按类型与 id 排序 → disabled → whitelist）。 */
    public static String encode(RiskSnapshot snapshot) {
        StringBuilder out = new StringBuilder();
        snapshot.entityLevels().entrySet().stream()
                .sorted(Map.Entry.comparingByKey(
                        Comparator.comparing(EntityKey::type).thenComparing(EntityKey::id)))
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
