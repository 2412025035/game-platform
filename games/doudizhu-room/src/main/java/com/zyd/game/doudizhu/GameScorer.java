package com.zyd.game.doudizhu;

/**
 * <b>计分</b>：一局结束（或中途结束）时把「谁赢、叫了几分、几个炸弹」换算成每个座位的分数变化。
 *
 * <h2>规则</h2>
 * 基础分 = 叫分（1–3）× 倍数，倍数从 1 起每个炸弹 / 王炸 ×2，春天再 ×2。
 * 地主与每个农民各结一次：<b>地主赢</b>时地主 {@code +2×base}、每个农民 {@code -base}；
 * <b>农民赢</b>时反过来。三个座位净和为零。
 *
 * <h2>为什么倍数是参数量而不是内部数出来的</h2>
 * 炸弹倍数取决于对局里实际出过几个炸弹，那是房间插件（有完整出牌历史）才知道的事；
 * 本类是纯函数，只做算术。春天判定同理，由调用方给出。
 */
public final class GameScorer {

    private GameScorer() {
    }

    /**
     * 一局结算。
     *
     * @param landlordSeat      地主座位
     * @param bid               叫分（地主叫的分数，1–3）
     * @param bombs             本局炸弹 / 王炸总数
     * @param spring            是否春天（地主赢且农民一张没出，或农民赢且地主只出了一次）
     * @param landlordWon       地主是否获胜
     * @return 每个座位的分数变化（座位号 → 变化）
     */
    public static java.util.Map<Integer, Long> settle(int landlordSeat, int bid, int bombs, boolean spring,
                                                     boolean landlordWon) {
        if (bid < 1 || bid > 3) {
            throw new IllegalArgumentException("叫分必须在 1–3: " + bid);
        }
        if (bombs < 0) {
            throw new IllegalArgumentException("炸弹数不能为负: " + bombs);
        }
        long base = (long) bid << bombs; // bid × 2^bombs
        if (spring) {
            base <<= 1;
        }
        // 座位固定 0..2（斗地主三人）。地主拿两份、每个农民拿一份，净和为零。
        java.util.Map<Integer, Long> deltas = new java.util.TreeMap<>();
        for (int seat = 0; seat < 3; seat++) {
            boolean landlord = seat == landlordSeat;
            long magnitude = landlord ? 2 * base : base;
            boolean gains = landlord == landlordWon;
            deltas.put(seat, gains ? magnitude : -magnitude);
        }
        return deltas;
    }
}
