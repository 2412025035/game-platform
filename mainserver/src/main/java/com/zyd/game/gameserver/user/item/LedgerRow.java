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
 * <h2>为什么一行里同时有增量与溢出三数</h2>
 * 溢出（截断 / 拒收 / 折算余数）是「该发没发」的事实，必须能回答玩家
 * 「我领了 100 怎么只到账 20」。只留 {@code delta}（实发）的话，这条咨询就只能靠猜；
 * 把「应发 / 实发 / 溢出 / 去向」都留在同一行，答案就在数据里。
 *
 * <p><b>{@code delta} 可以为 0</b>：整件拒收、或上限已满截断到 0 时，余额一个字节都没变，
 * 但这一行必须存在 —— 它解释的是「应发 5、实发 0、溢出 5」。所以「增量为 0」不再是
 * 拒绝的理由，条件是「总得解释点什么」（{@code overflow > 0}）。
 *
 * <p><b>溢出记录与物品形态无关</b>：形态 R 的物品同样出这一行（{@code delta = 实发}，
 * 全部溢出时为 0）。截断最常发生在货币与道具上，只记形态 L 等于对最该查的那类没记录。
 *
 * @param commandId     命令幂等键
 * @param userId        用户
 * @param type          物品类型
 * @param defineId      定义 id
 * @param delta         带符号增量（负数 = 扣减；0 = 什么都没变，但下面有溢出要解释）
 * @param payloadDigest 命令载荷摘要（同键不同载荷必须被拒绝）
 * @param reason        变更原因（负数必须能解释）
 * @param occurredAtMs  变更时刻
 * @param requested     应发 / 应扣量（原始意图）
 * @param granted       实发 / 实扣量（真正进入持有量的部分）
 * @param overflow      溢出量（= {@code requested - granted}）
 * @param policy        溢出策略（{@code clamp} / {@code mail} / {@code reject} / {@code convert}）；
 *                      本次没溢出时为空串
 * @param remainder     折算余数（凑不满一份，按截断丢弃）
 */
public record LedgerRow(String commandId, long userId, ItemType type, int defineId, long delta,
                        String payloadDigest, String reason, long occurredAtMs,
                        long requested, long granted, long overflow, String policy, long remainder) {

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
        if (requested < 0 || granted < 0 || overflow < 0 || remainder < 0) {
            throw new IllegalArgumentException("数量字段不能为负：requested=" + requested
                    + " granted=" + granted + " overflow=" + overflow + " remainder=" + remainder);
        }
        if (delta == 0 && overflow <= 0) {
            // 什么都没改、又没有溢出可解释：这行不该存在（多半是调用方把 0 增量塞进来了）。
            throw new IllegalArgumentException("增量为 0 的行必须带溢出：一行什么都没改、"
                    + "又没有溢出可解释，就不该落库");
        }
        if (requested > 0 && granted + overflow != requested) {
            throw new IllegalArgumentException("应发必须等于实发 + 溢出：requested=" + requested
                    + " granted=" + granted + " overflow=" + overflow);
        }
        if (policy == null) {
            policy = "";
        }
        if (payloadDigest == null || payloadDigest.isBlank()) {
            throw new IllegalArgumentException("payloadDigest 不能为空");
        }
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("reason 不能为空");
        }
    }

    /**
     * 没有溢出可解释的普通行（扣减、未触发的发放）。
     *
     * @param signedDelta 带符号增量；<b>不能为 0</b>
     */
    public static LedgerRow plain(String commandId, long userId, ItemType type, int defineId,
                                  long signedDelta, String payloadDigest, String reason,
                                  long occurredAtMs) {
        long applied = Math.abs(signedDelta);
        return new LedgerRow(commandId, userId, type, defineId, signedDelta, payloadDigest, reason,
                occurredAtMs, applied, applied, 0L, "", 0L);
    }

    /** 本次是否真的触发了溢出处理。 */
    public boolean hasOverflow() {
        return overflow > 0L;
    }

    /** 编解码（关服兜底与 outbox 用）。 */
    public static final JournalCodec<LedgerRow> CODEC = new JournalCodec<>() {

        @Override
        public Map<String, Object> encode(LedgerRow row) {
            return Map.ofEntries(
                    Map.entry("commandId", row.commandId()),
                    Map.entry("userId", row.userId()),
                    Map.entry("type", row.type().storageName()),
                    Map.entry("defineId", row.defineId()),
                    Map.entry("delta", row.delta()),
                    Map.entry("payloadDigest", row.payloadDigest()),
                    Map.entry("reason", row.reason()),
                    Map.entry("occurredAtMs", row.occurredAtMs()),
                    Map.entry("requested", row.requested()),
                    Map.entry("granted", row.granted()),
                    Map.entry("overflow", row.overflow()),
                    Map.entry("policy", row.policy()),
                    Map.entry("remainder", row.remainder()));
        }

        @Override
        public LedgerRow decode(Map<String, Object> row) {
            // 老文件（补列之前写下的 outbox 行）没有溢出字段：按「没溢出」补齐，
            // 保证库恢复后回放得出与当初一致的行。
            return new LedgerRow(
                    String.valueOf(row.get("commandId")),
                    ((Number) row.get("userId")).longValue(),
                    ItemType.ofStorageName(String.valueOf(row.get("type"))),
                    ((Number) row.get("defineId")).intValue(),
                    ((Number) row.get("delta")).longValue(),
                    String.valueOf(row.get("payloadDigest")),
                    String.valueOf(row.get("reason")),
                    ((Number) row.get("occurredAtMs")).longValue(),
                    longOf(row, "requested"),
                    longOf(row, "granted"),
                    longOf(row, "overflow"),
                    stringOf(row, "policy"),
                    longOf(row, "remainder"));
        }

        private static long longOf(Map<String, Object> row, String key) {
            Object value = row.get(key);
            return value == null ? 0L : ((Number) value).longValue();
        }

        private static String stringOf(Map<String, Object> row, String key) {
            Object value = row.get(key);
            return value == null ? "" : String.valueOf(value);
        }
    };
}