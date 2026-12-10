package com.zyd.game.gameserver.user.item;

import java.util.Map;

import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.storage.append.JournalCodec;

/**
 * <b>一行物品审计流水</b>：{@code user_item_ledger} 的一行。
 *
 * <p>它是只追加的事实：同一条命令对同一个（类型, 定义）只有一行，靠表上的
 * {@code UNIQUE (CommandId, ItemType, DefineId)} 保证。所以重试与 outbox 回放都安全 ——
 * 写入用 {@code ON DUPLICATE KEY UPDATE Seq = Seq}，重复插入是无害的空操作。
 *
 * @param commandId     命令幂等键
 * @param userId        用户
 * @param type          物品类型
 * @param defineId      定义 id
 * @param delta         带符号增量（负数 = 扣减）
 * @param payloadDigest 命令载荷摘要（同键不同载荷必须被拒绝）
 * @param reason        变更原因（负数必须能解释）
 * @param occurredAtMs  变更时刻
 */
public record LedgerRow(String commandId, long userId, ItemType type, int defineId, long delta,
                        String payloadDigest, String reason, long occurredAtMs) {

    public LedgerRow {
        if (commandId == null || commandId.isBlank()) {
            throw new IllegalArgumentException("commandId 不能为空");
        }
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正：" + userId);
        }
        if (type == null) {
            throw new IllegalArgumentException("物品类型不能为空");
        }
        if (defineId <= 0) {
            throw new IllegalArgumentException("定义 id 必须为正：" + defineId);
        }
        if (delta == 0) {
            throw new IllegalArgumentException("增量不能为 0：不产生记录的行不该落库");
        }
        if (payloadDigest == null || payloadDigest.isBlank()) {
            throw new IllegalArgumentException("payloadDigest 不能为空");
        }
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("reason 不能为空");
        }
    }

    /** 编解码（关服兜底与 outbox 用）。 */
    public static final JournalCodec<LedgerRow> CODEC = new JournalCodec<>() {

        @Override
        public Map<String, Object> encode(LedgerRow row) {
            return Map.of(
                    "commandId", row.commandId(),
                    "userId", row.userId(),
                    "type", row.type().storageName(),
                    "defineId", row.defineId(),
                    "delta", row.delta(),
                    "payloadDigest", row.payloadDigest(),
                    "reason", row.reason(),
                    "occurredAtMs", row.occurredAtMs());
        }

        @Override
        public LedgerRow decode(Map<String, Object> row) {
            return new LedgerRow(
                    String.valueOf(row.get("commandId")),
                    ((Number) row.get("userId")).longValue(),
                    ItemType.ofStorageName(String.valueOf(row.get("type"))),
                    ((Number) row.get("defineId")).intValue(),
                    ((Number) row.get("delta")).longValue(),
                    String.valueOf(row.get("payloadDigest")),
                    String.valueOf(row.get("reason")),
                    ((Number) row.get("occurredAtMs")).longValue());
        }
    };
}
