package com.zyd.game.gameserver.user.item;

import java.util.Map;

import com.zyd.game.misc.storage.append.JournalCodec;

/**
 * <b>一行命令记录</b>：{@code user_item_command} 的一行。
 *
 * <p>它是判重依据：主键是 {@code CommandId}。写入用
 * {@code ON DUPLICATE KEY UPDATE Result = Result}，所以重试与 outbox 回放不会重复记账。
 *
 * <p><b>与旧实现的一个语义变化</b>：旧实现把「主键冲突」当成「并发重复已发生」的诊断信号并抛异常；
 * 现在冲突可能是回放，两者在 SQL 层不可区分。正确性的保证从来不是那条诊断，
 * 而是「同一用户只有一个写者」—— 诊断退化成计数（见 {@link JournalItemCommandRecordStore}）。
 *
 * @param commandId     幂等键
 * @param userId        目标用户
 * @param payloadDigest 载荷摘要
 * @param result        结论名（{@code ItemResult} 的 {@code name()}）
 * @param createdAtMs   受理时刻（保留期按它清理）
 */
public record CommandRow(String commandId, long userId, String payloadDigest, String result,
                         long createdAtMs) {

    public CommandRow {
        if (commandId == null || commandId.isBlank()) {
            throw new IllegalArgumentException("commandId 不能为空");
        }
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正：" + userId);
        }
        if (payloadDigest == null || payloadDigest.isBlank()) {
            throw new IllegalArgumentException("payloadDigest 不能为空");
        }
        if (result == null || result.isBlank()) {
            throw new IllegalArgumentException("result 不能为空");
        }
    }

    /** 编解码（关服兜底与 outbox 用）。 */
    public static final JournalCodec<CommandRow> CODEC = new JournalCodec<>() {

        @Override
        public Map<String, Object> encode(CommandRow row) {
            return Map.of(
                    "commandId", row.commandId(),
                    "userId", row.userId(),
                    "payloadDigest", row.payloadDigest(),
                    "result", row.result(),
                    "createdAtMs", row.createdAtMs());
        }

        @Override
        public CommandRow decode(Map<String, Object> row) {
            return new CommandRow(
                    String.valueOf(row.get("commandId")),
                    ((Number) row.get("userId")).longValue(),
                    String.valueOf(row.get("payloadDigest")),
                    String.valueOf(row.get("result")),
                    ((Number) row.get("createdAtMs")).longValue());
        }
    };
}
