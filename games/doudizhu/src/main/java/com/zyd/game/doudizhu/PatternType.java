package com.zyd.game.doudizhu;

/**
 * <b>牌型种类</b>。顺序即强弱：靠后的种类压得住靠前的（炸弹压一切普通牌型，王炸最大）。
 *
 * <p>同种类比较看「主点数」（见 {@link CardPattern#rank()}）与张数，不看花色。
 */
public enum PatternType {

    /** 单张。 */
    SINGLE(1),
    /** 对子。 */
    PAIR(2),
    /** 三张。 */
    TRIPLE(3),
    /** 三带一。 */
    TRIPLE_SINGLE(4),
    /** 三带二（带一对）。 */
    TRIPLE_PAIR(5),
    /** 顺子（≥5 张连续单张）。 */
    STRAIGHT(5),
    /** 连对（≥3 对连续）。 */
    STRAIGHT_PAIR(6),
    /** 飞机（≥2 组连续三张，不带）。 */
    PLANE(6),
    /** 飞机带单。 */
    PLANE_SINGLE(8),
    /** 飞机带对。 */
    PLANE_PAIR(10),
    /** 四带二（带两单）。 */
    FOUR_SINGLE(6),
    /** 四带二（带两对）。 */
    FOUR_PAIR(8),
    /** 炸弹（四张同点）。 */
    BOMB(4),
    /** 王炸（大小王）。 */
    ROCKET(2);

    private final int minCards;

    PatternType(int minCards) {
        this.minCards = minCards;
    }

    /** @return 该牌型最少需要的张数 */
    public int minCards() {
        return minCards;
    }

    /** @return 是不是炸弹类（炸弹 / 王炸）；它们能压任何普通牌型 */
    public boolean bomb() {
        return this == BOMB || this == ROCKET;
    }
}
