package com.zyd.game.gameserver.risk;

import java.util.Map;

import com.zyd.game.misc.storage.append.JournalCodec;
import com.zyd.game.risk.CommandType;
import com.zyd.game.risk.RiskSignalResult;

/**
 * <b>一条行为信号</b>：{@code risk_signal_log} 的一行，只问「谁、何时、做了什么、结果如何」。
 *
 * <h2>为什么不记业务内容</h2>
 * 物品详情、坐标列表、聊天内容、完整 payload 一律不进来：它们会让表量级爆炸，
 * 也有隐私与合规风险。脚本识别需要的是<b>间隔与结论</b>，不是内容。
 *
 * <h2>为什么可以重复落库</h2>
 * 主键 {@code (UserId, ServerTsMs, Seq, Cmd)} 由采集点自然给出，重试与 outbox 回放
 * 命中同一个键就变成空操作（写入用 {@code ON DUPLICATE KEY UPDATE ServerTsMs = ServerTsMs}）。
 *
 * @param userId      玩家 id（分片键）
 * @param accountId   账号 id；拿不到时为 0（<b>不为它触发一次数据库查询</b>）
 * @param cmd         指令字
 * @param commandType 指令粗分类；未分类时为 {@code null}（落库写空串）
 * @param seq         该 (玩家, 指令) 在本进程内的序号（从 1 起）
 * @param serverTsMs  服务端时刻（epoch 毫秒）
 * @param intervalMs  与上一条同(玩家, 指令)的间隔；首条为 -1
 * @param result      结论
 */
public record RiskSignal(long userId, long accountId, String cmd, CommandType commandType,
                         long seq, long serverTsMs, long intervalMs, RiskSignalResult result) {

    public RiskSignal {
        if (cmd == null || cmd.isBlank()) {
            throw new IllegalArgumentException("cmd 不能为空");
        }
        if (result == null) {
            throw new IllegalArgumentException("result 不能为空");
        }
    }

    /** 指令分类的落库形式：未分类写空串（不用 "null"，查询时不会被误当成一个分类）。 */
    public String commandTypeName() {
        return commandType == null ? "" : commandType.name();
    }

    /** 编解码（关服兜底与 outbox 用）。 */
    public static final JournalCodec<RiskSignal> CODEC = new JournalCodec<>() {

        @Override
        public Map<String, Object> encode(RiskSignal row) {
            return Map.ofEntries(
                    Map.entry("userId", row.userId()),
                    Map.entry("accountId", row.accountId()),
                    Map.entry("cmd", row.cmd()),
                    Map.entry("commandType", row.commandTypeName()),
                    Map.entry("seq", row.seq()),
                    Map.entry("serverTsMs", row.serverTsMs()),
                    Map.entry("intervalMs", row.intervalMs()),
                    Map.entry("result", row.result().name()));
        }

        @Override
        public RiskSignal decode(Map<String, Object> row) {
            String type = stringOf(row, "commandType");
            return new RiskSignal(
                    ((Number) row.get("userId")).longValue(),
                    longOf(row, "accountId"),
                    String.valueOf(row.get("cmd")),
                    type.isEmpty() ? null : CommandType.valueOf(type),
                    ((Number) row.get("seq")).longValue(),
                    ((Number) row.get("serverTsMs")).longValue(),
                    longOf(row, "intervalMs"),
                    RiskSignalResult.valueOf(String.valueOf(row.get("result"))));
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
