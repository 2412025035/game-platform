package com.zyd.game.rpc.match;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * {@code 2_103 MatchResultNotify.route} 的可解析表示：玩家 / 游戏服据此知道房间在哪个跨服分组。
 *
 * <h2>串格式</h2>
 * <pre>purpose=ddz-room;snapshotVersion=3;groupIndex=1;ownerNodeId=cross-1;ownerEpoch=7</pre>
 *
 * <p>只做「格式化 + 解析」：链路 A 下客户端不直接用它寻址（进房仍经游戏服网关按区服路由），
 * 它用于排障展示与路径 B 直连网关的预留。解析对未知键 / 缺键返回空，不猜默认值。
 *
 * @param purpose         跨服用途名
 * @param snapshotVersion 战区快照版本
 * @param groupIndex      逻辑战区分组号
 * @param ownerNodeId     该组当前承载节点
 * @param ownerEpoch      该组当前租约代次
 */
public record MatchResultRoute(String purpose, long snapshotVersion, int groupIndex, String ownerNodeId,
                               long ownerEpoch) {

    public MatchResultRoute {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(ownerNodeId, "ownerNodeId");
    }

    /** 格式化为 {@code 2_103.route} 字符串。 */
    public String format() {
        return "purpose=" + purpose
                + ";snapshotVersion=" + snapshotVersion
                + ";groupIndex=" + groupIndex
                + ";ownerNodeId=" + ownerNodeId
                + ";ownerEpoch=" + ownerEpoch;
    }

    /** 解析 {@link #format()} 产出的字符串；不合法 / 缺键 / 未知键都返回空。 */
    public static Optional<MatchResultRoute> parse(String text) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (String token : text.trim().split(";")) {
            int eq = token.indexOf('=');
            if (eq <= 0 || eq == token.length() - 1) {
                return Optional.empty();
            }
            String key = token.substring(0, eq).trim();
            if (!isKnownKey(key) || values.put(key, token.substring(eq + 1).trim()) != null) {
                return Optional.empty();
            }
        }
        try {
            if (!values.containsKey("purpose") || !values.containsKey("snapshotVersion")
                    || !values.containsKey("groupIndex") || !values.containsKey("ownerNodeId")
                    || !values.containsKey("ownerEpoch")) {
                return Optional.empty();
            }
            String purpose = values.get("purpose");
            String ownerNodeId = values.get("ownerNodeId");
            if (purpose.isEmpty() || ownerNodeId.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(new MatchResultRoute(purpose,
                    Long.parseLong(values.get("snapshotVersion")),
                    Integer.parseInt(values.get("groupIndex")),
                    ownerNodeId,
                    Long.parseLong(values.get("ownerEpoch"))));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    private static boolean isKnownKey(String key) {
        return switch (key) {
            case "purpose", "snapshotVersion", "groupIndex", "ownerNodeId", "ownerEpoch" -> true;
            default -> false;
        };
    }
}
