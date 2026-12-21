package com.zyd.game.doudizhu;

/**
 * <b>一张牌</b>，用 {@code 0..53} 的编号表示。
 *
 * <h2>为什么是编号而不是对象树</h2>
 * 牌在协议上就是一组编号（{@code repeated int32 cardIds}），在服务端要频繁排序、分组、比较。
 * 用编号 + 静态换算方法，序列化不需要映射表，比较就是整数比较；需要「花色」这类展示信息时
 * 现算即可。编号布局：
 * <ul>
 *   <li>{@code 0..51}：{@code 13} 个点数 × {@code 4} 个花色，{@code id = suit * 13 + (rank - 3)}；</li>
 *   <li>{@code 52}：小王；{@code 53}：大王。</li>
 * </ul>
 *
 * @param id 牌编号，{@code 0..53}
 */
public record Card(int id) {

    /** 一副牌的牌数。 */
    public static final int DECK_SIZE = 54;

    /** 最小点数（3）。 */
    public static final int MIN_RANK = 3;
    /** 最大普通点数（2）。 */
    public static final int MAX_RANK = 15;
    /** 小王点数。 */
    public static final int SMALL_JOKER_RANK = 16;
    /** 大王点数。 */
    public static final int BIG_JOKER_RANK = 17;

    public Card {
        if (id < 0 || id >= DECK_SIZE) {
            throw new IllegalArgumentException("牌编号越界: " + id);
        }
    }

    /**
     * 点数：{@code 3..15} 依次是 3…10、J、Q、K、A、2；小王 {@code 16}，大王 {@code 17}。
     *
     * <p>比较牌大小就是比较它，所以顺子/连对/飞机的「连续」也是它加一。
     *
     * @return 点数
     */
    public int rank() {
        return id >= 52 ? id - 36 : id % 13 + 3;
    }

    /**
     * 花色：{@code 0..3}；王返回 {@code -1}（王没有花色）。
     *
     * @return 花色
     */
    public int suit() {
        return id >= 52 ? -1 : id / 13;
    }

    /** @return 是不是王（大小王之一） */
    public boolean joker() {
        return id >= 52;
    }

    /** @return 展示名，如 {@code "♠A"}、{@code "小王"} */
    public String name() {
        if (id == 52) {
            return "小王";
        }
        if (id == 53) {
            return "大王";
        }
        String[] suits = {"♠", "♥", "♣", "♦"};
        String[] ranks = {"3", "4", "5", "6", "7", "8", "9", "10", "J", "Q", "K", "A", "2"};
        return suits[suit()] + ranks[rank() - 3];
    }
}
