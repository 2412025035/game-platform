package com.zyd.game.misc.room.core;

import java.util.Map;

/**
 * 一局结束后的结算结果（由插件产出，框架负责下发与落库，见设计 §8）。
 *
 * @param scoreDeltas 每个座位的分数变化（座位号 → 变化值）；未出现的座位视为 0
 * @param winnerSeat  胜者座位；{-1} 表示平局或无单一胜者
 * @param summary     人读摘要（日志 / 战绩用）
 * @param detail      可选的战绩详情字节（插件自己的 proto 编码）
 */
public record SettlementOutcome(Map<Integer, Long> scoreDeltas, int winnerSeat, String summary, byte[] detail) {

    public SettlementOutcome {
        scoreDeltas = scoreDeltas == null ? Map.of() : Map.copyOf(scoreDeltas);
        summary = summary == null ? "" : summary;
        detail = detail == null ? new byte[0] : detail.clone();
    }

    @Override
    public byte[] detail() {
        return detail.clone();
    }

    /** 无输赢的空结算（例如中途全部离开）。 */
    public static SettlementOutcome none(String summary) {
        return new SettlementOutcome(Map.of(), -1, summary, new byte[0]);
    }
}
