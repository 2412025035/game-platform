package com.zyd.game.doudizhu;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.random.RandomGenerator;

/**
 * <b>牌堆</b>：一副 54 张牌的发牌与洗牌。
 *
 * <h2>随机源为什么必须由调用方传入</h2>
 * 发牌公平性直接决定这局能不能玩：用 {@link Math#random()} 或可预测的种子，等于把牌面
 * 泄漏给能猜到序列的客户端。房间插件传的是服务端安全随机源（{@code GameContext#random()}），
 * 用例传固定种子以便复现。本类自己从不取随机源。
 */
public final class Deck {

    /** 一副完整的牌（按编号升序）。 */
    private static final List<Integer> FULL = fullDeck();

    private Deck() {
    }

    private static List<Integer> fullDeck() {
        List<Integer> ids = new ArrayList<>(Card.DECK_SIZE);
        for (int i = 0; i < Card.DECK_SIZE; i++) {
            ids.add(i);
        }
        return List.copyOf(ids);
    }

    /**
     * 洗好的一副牌（Fisher–Yates）。
     *
     * @param random 随机源（生产必须是安全随机）
     * @return 新的可变列表，54 张、无重复
     */
    public static List<Integer> shuffled(RandomGenerator random) {
        List<Integer> ids = new ArrayList<>(FULL);
        for (int i = ids.size() - 1; i > 0; i--) {
            int j = random.nextInt(i + 1);
            Collections.swap(ids, i, j);
        }
        return ids;
    }

    /**
     * 发牌：前三家各 {@code handSize} 张，余下的做底牌。
     *
     * @param shuffled 洗好的牌
     * @param players  玩家数
     * @param handSize 每人手牌数
     * @return 结果；{@code players * handSize} 不能超过牌数
     * @throws IllegalArgumentException 参数非法或牌数不够
     */
    public static Deal deal(List<Integer> shuffled, int players, int handSize) {
        if (players < 1) {
            throw new IllegalArgumentException("玩家数必须为正: " + players);
        }
        if (handSize < 1) {
            throw new IllegalArgumentException("手牌数必须为正: " + handSize);
        }
        if (shuffled == null || shuffled.size() != Card.DECK_SIZE) {
            throw new IllegalArgumentException("必须是完整的一副牌（54 张）");
        }
        int total = players * handSize;
        if (total > Card.DECK_SIZE) {
            throw new IllegalArgumentException("牌不够发: " + players + "×" + handSize + " > " + Card.DECK_SIZE);
        }
        List<List<Integer>> hands = new ArrayList<>(players);
        int cursor = 0;
        for (int p = 0; p < players; p++) {
            hands.add(new ArrayList<>(shuffled.subList(cursor, cursor + handSize)));
            cursor += handSize;
        }
        List<Integer> bottom = new ArrayList<>(shuffled.subList(cursor, shuffled.size()));
        return new Deal(hands, bottom);
    }

    /**
     * 发牌结果。
     *
     * @param hands  每家手牌（已升序排序，便于展示与规则判断）
     * @param bottom 底牌
     */
    public record Deal(List<List<Integer>> hands, List<Integer> bottom) {

        public Deal {
            List<List<Integer>> sortedHands = new ArrayList<>(hands.size());
            for (List<Integer> hand : hands) {
                List<Integer> copy = new ArrayList<>(hand);
                Collections.sort(copy);
                sortedHands.add(List.copyOf(copy));
            }
            hands = List.copyOf(sortedHands);
            List<Integer> sortedBottom = new ArrayList<>(bottom);
            Collections.sort(sortedBottom);
            bottom = List.copyOf(sortedBottom);
        }

        /** @param index 玩家下标 @return 该玩家手牌（不可变、升序） */
        public List<Integer> hand(int index) {
            return hands.get(index);
        }
    }
}
