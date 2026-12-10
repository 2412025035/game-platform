package com.zyd.game.gameserver.user.item;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;

/**
 * <b>命令载荷摘要</b>：判断「同 commandId 的两条命令内容是否一致」的唯一口径。
 *
 * <p>命令记录与审计流水都存这份摘要。按 (类型, 定义 id) <b>排序后</b>拼接 ——
 * 调用方合并物品的顺序不该影响判重。
 */
final class ItemCommandDigests {

    private ItemCommandDigests() {
    }

    static String digestOf(ItemCommand command) {
        return digestOf(command.userId(), command.reason(), command.deltas());
    }

    static String digestOf(long userId, String reason, List<ItemCommand.Delta> deltas) {
        List<ItemCommand.Delta> sorted = new ArrayList<>(deltas);
        sorted.sort((a, b) -> {
            int byType = a.type().storageName().compareTo(b.type().storageName());
            return byType != 0 ? byType : Integer.compare(a.defineId(), b.defineId());
        });
        StringBuilder text = new StringBuilder();
        text.append(userId).append('|').append(reason);
        for (ItemCommand.Delta delta : sorted) {
            text.append('|').append(delta.type().storageName())
                    .append(':').append(delta.defineId())
                    .append(':').append(delta.delta());
        }
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(sha.digest(text.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 不提供 SHA-256", e);
        }
    }

    /** 两条命令内容是否一致（顺序无关；同一条命令里不会出现重复的 (类型, 定义 id)）。 */
    static boolean sameContent(ItemCommand a, ItemCommand b) {
        return a.userId() == b.userId()
                && a.reason().equals(b.reason())
                && a.deltas().size() == b.deltas().size()
                && new HashSet<>(a.deltas()).containsAll(b.deltas());
    }
}
