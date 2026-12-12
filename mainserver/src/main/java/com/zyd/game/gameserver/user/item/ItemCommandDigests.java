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
        StringBuilder text = commandText(userId, reason, deltas);
        return sha256(text);
    }

    /**
     * 整张兑换单的意图摘要：<b>同时覆盖扣减侧与发放侧</b>，并与普通单侧命令的摘要域分开。
     *
     * <p>它保存在 {@code <exchangeId>:d} 的命令记录里。这样即使崩溃时只有扣减成功，
     * 重试也能证明「本次发放清单就是当时那份」，而不是利用缺失的 {@code :g} 记录改换奖励。
     * 两侧分别拼接并加边界，避免把同一物品的正负增量混在一个列表里产生歧义。
     */
    static String digestOfExchange(long userId, List<ItemCommand.Delta> deduct,
                                    List<ItemCommand.Delta> grant) {
        StringBuilder text = new StringBuilder("exchange-v1|").append(userId).append("|EXCHANGE|d");
        appendDeltas(text, deduct);
        text.append("|g");
        appendDeltas(text, grant);
        return sha256(text);
    }

    private static StringBuilder commandText(long userId, String reason,
                                             List<ItemCommand.Delta> deltas) {
        StringBuilder text = new StringBuilder();
        text.append(userId).append('|').append(reason);
        appendDeltas(text, deltas);
        return text;
    }

    private static void appendDeltas(StringBuilder text, List<ItemCommand.Delta> deltas) {
        List<ItemCommand.Delta> sorted = new ArrayList<>(deltas);
        sorted.sort((a, b) -> {
            int byType = a.type().storageName().compareTo(b.type().storageName());
            return byType != 0 ? byType : Integer.compare(a.defineId(), b.defineId());
        });
        for (ItemCommand.Delta delta : sorted) {
            text.append('|').append(delta.type().storageName())
                    .append(':').append(delta.defineId())
                    .append(':').append(delta.delta());
        }
    }

    private static String sha256(StringBuilder text) {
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
