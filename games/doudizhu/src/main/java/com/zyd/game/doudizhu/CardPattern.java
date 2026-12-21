package com.zyd.game.doudizhu;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * <b>一次出牌的牌型</b>：种类 + 主点数 + 张数。
 *
 * <h2>为什么识别结果里带主点数</h2>
 * 压牌规则只问三件事：同种类、同张数、主点数更大（炸弹另算）。把主点数在识别时一次算好，
 * 比较就只剩三个整数判断，不至于在比较时再分一次牌型（那是最容易两边写不一致的地方）。
 *
 * <h2>主点数怎么取</h2>
 * <ul>
 *   <li>单张 / 对子 / 三张 / 带牌 / 炸弹：那张牌的 {@link Card#rank()}；</li>
 *   <li>顺子 / 连对 / 飞机：<b>最高的</b>那组点数；</li>
 *   <li>王炸：{@link Card#BIG_JOKER_RANK}。</li>
 * </ul>
 *
 * <p><b>不可变</b>：{@code cards} 是升序不可变列表，可以跨线程传递。
 *
 * @param type 牌型种类
 * @param rank 主点数
 * @param cards 组成它的牌（升序）
 */
public record CardPattern(PatternType type, int rank, List<Integer> cards) {

    /** 可以进顺子 / 连对 / 飞机的最大点数（A）；2 与大小王不能进。 */
    public static final int MAX_SEQUENCE_RANK = 14;

    public CardPattern {
        cards = List.copyOf(cards);
    }

    /** @return 张数 */
    public int cardCount() {
        return cards.size();
    }

    /** @return 是不是炸弹类 */
    public boolean bomb() {
        return type.bomb();
    }

    /**
     * 本牌型能否压住 {@code previous}。
     *
     * @param previous 上一手；{@code null} 表示自由出牌
     * @return 能否压
     */
    public boolean beats(CardPattern previous) {
        if (previous == null) {
            return true;
        }
        if (type == PatternType.ROCKET) {
            return previous.type != PatternType.ROCKET;
        }
        if (previous.type == PatternType.ROCKET) {
            return false;
        }
        if (type == PatternType.BOMB && previous.type != PatternType.BOMB) {
            return true;
        }
        if (previous.type == PatternType.BOMB && type != PatternType.BOMB) {
            return false;
        }
        return type == previous.type && cardCount() == previous.cardCount() && rank > previous.rank;
    }

    /**
     * <b>识别牌型</b>。
     *
     * @param ids 打出的牌（{@code 0..53}，允许乱序，不允许重复）
     * @return 牌型；不是合法牌型时为空
     * @throws IllegalArgumentException 编号越界、重复或为空
     */
    public static Optional<CardPattern> parse(List<Integer> ids) {
        if (ids == null || ids.isEmpty()) {
            throw new IllegalArgumentException("出牌不能为空");
        }
        List<Integer> cards = new ArrayList<>(ids);
        Collections.sort(cards);
        for (int i = 0; i < cards.size(); i++) {
            Card card = new Card(cards.get(i));
            if (i > 0 && cards.get(i - 1).intValue() == cards.get(i).intValue()) {
                throw new IllegalArgumentException("同一张牌出现两次: " + card.name());
            }
        }
        int n = cards.size();
        Map<Integer, Integer> counts = new TreeMap<>();
        for (int id : cards) {
            counts.merge(new Card(id).rank(), 1, Integer::sum);
        }

        // 王炸：唯一的两张王。
        if (n == 2 && counts.size() == 2 && counts.containsKey(Card.SMALL_JOKER_RANK)
                && counts.containsKey(Card.BIG_JOKER_RANK)) {
            return Optional.of(new CardPattern(PatternType.ROCKET, Card.BIG_JOKER_RANK, cards));
        }
        // 炸弹：四张同点。
        if (n == 4 && counts.size() == 1) {
            return Optional.of(new CardPattern(PatternType.BOMB, new Card(cards.get(0)).rank(), cards));
        }
        // 顺子：≥5 张连续单张，2 与王不能进。
        if (n >= 5 && allCounts(counts, 1) && consecutive(counts) && maxRank(counts) <= MAX_SEQUENCE_RANK) {
            return Optional.of(new CardPattern(PatternType.STRAIGHT, maxRank(counts), cards));
        }
        // 连对：≥3 对连续。
        if (n >= 6 && n % 2 == 0 && allCounts(counts, 2) && counts.size() >= 3
                && consecutive(counts) && maxRank(counts) <= MAX_SEQUENCE_RANK) {
            return Optional.of(new CardPattern(PatternType.STRAIGHT_PAIR, maxRank(counts), cards));
        }
        // 飞机系列：只看「恰好三张」的点数，且必须连续。
        List<Integer> tripleRanks = ranksWithCount(counts, 3);
        if (tripleRanks.size() >= 2 && consecutiveRanks(tripleRanks)
                && tripleRanks.get(tripleRanks.size() - 1) <= MAX_SEQUENCE_RANK) {
            int k = tripleRanks.size();
            int main = tripleRanks.get(k - 1);
            if (n == 3 * k) {
                return Optional.of(new CardPattern(PatternType.PLANE, main, cards));
            }
            if (n == 4 * k) {
                return Optional.of(new CardPattern(PatternType.PLANE_SINGLE, main, cards));
            }
            if (n == 5 * k) {
                return Optional.of(new CardPattern(PatternType.PLANE_PAIR, main, cards));
            }
        }
        // 四带二：一个炸弹 + 两张单。
        List<Integer> quadRanks = ranksWithCount(counts, 4);
        if (quadRanks.size() == 1) {
            int main = quadRanks.get(0);
            if (n == 6) {
                return Optional.of(new CardPattern(PatternType.FOUR_SINGLE, main, cards));
            }
            if (n == 8) {
                // 余下四张必须是两对（或两张同点也算一对）。
                Map<Integer, Integer> rest = new TreeMap<>(counts);
                rest.remove(main);
                boolean twoPairs = rest.size() == 2 && allCounts(rest, 2);
                // 恰好两对；其余形态（如三张 + 单张）不算。
                if (twoPairs) {
                    return Optional.of(new CardPattern(PatternType.FOUR_PAIR, main, cards));
                }
            }
        }
        // 三带系列。
        if (n == 4 && tripleRanks.size() == 1) {
            return Optional.of(new CardPattern(PatternType.TRIPLE_SINGLE, tripleRanks.get(0), cards));
        }
        if (n == 5 && tripleRanks.size() == 1 && counts.size() == 2) {
            int pairRank = counts.keySet().stream().filter(r -> r != tripleRanks.get(0)).findFirst().orElseThrow();
            if (counts.get(pairRank) == 2) {
                return Optional.of(new CardPattern(PatternType.TRIPLE_PAIR, tripleRanks.get(0), cards));
            }
        }
        // 简单牌型。
        switch (n) {
            case 1:
                return Optional.of(new CardPattern(PatternType.SINGLE, new Card(cards.get(0)).rank(), cards));
            case 2:
                if (counts.size() == 1) {
                    return Optional.of(new CardPattern(PatternType.PAIR, new Card(cards.get(0)).rank(), cards));
                }
                break;
            case 3:
                if (counts.size() == 1) {
                    return Optional.of(new CardPattern(PatternType.TRIPLE, new Card(cards.get(0)).rank(), cards));
                }
                break;
            default:
                break;
        }
        return Optional.empty();
    }

    private static boolean allCounts(Map<Integer, Integer> counts, int expected) {
        return counts.values().stream().allMatch(c -> c == expected);
    }

    private static boolean consecutive(Map<Integer, Integer> counts) {
        return consecutiveRanks(new ArrayList<>(counts.keySet()));
    }

    private static boolean consecutiveRanks(List<Integer> sortedRanks) {
        for (int i = 1; i < sortedRanks.size(); i++) {
            if (sortedRanks.get(i) != sortedRanks.get(i - 1) + 1) {
                return false;
            }
        }
        return true;
    }

    private static int maxRank(Map<Integer, Integer> counts) {
        int max = 0;
        for (int rank : counts.keySet()) {
            max = Math.max(max, rank);
        }
        return max;
    }

    private static List<Integer> ranksWithCount(Map<Integer, Integer> counts, int count) {
        List<Integer> ranks = new ArrayList<>();
        counts.forEach((rank, c) -> {
            if (c == count) {
                ranks.add(rank);
            }
        });
        return ranks;
    }
}
