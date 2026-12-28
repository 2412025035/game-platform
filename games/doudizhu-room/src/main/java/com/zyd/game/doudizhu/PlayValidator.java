package com.zyd.game.doudizhu;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * <b>出牌校验与建议</b>：在自己手牌范围内判断一次出牌是否合法，并给出可压的最小若干手。
 *
 * <h2>为什么校验要拿手牌</h2>
 * 牌型合法不代表出得出去：客户端完全可能打出一张自己手里没有的牌（改包 / 状态错位）。
 * 「牌型合法」与「你确实持有这些牌」是两件事，必须都在服务端做，否则前者等于没做。
 *
 * <h2>建议为什么是启发式而不是全枚举</h2>
 * 20 张手牌的全量组合是爆炸量级，而提示只需要「最小的几手」、托管只需要「最小合法操作」。
 * 这里按牌型结构生成候选（每个核心点数一手、带牌取最小），过滤压牌规则后排序取前 N：
 * 不保证覆盖全部可出牌，但保证给出的每一手都合法（由 {@link CardPattern#parse} 复核）。
 */
public final class PlayValidator {

    private PlayValidator() {
    }

    /**
     * 校验一次出牌。
     *
     * @param hand     出牌者手牌
     * @param played   打出的牌
     * @param previous 上一手；{@code null} 表示自由出牌
     * @return 牌型；不合法时为空
     * @throws IllegalArgumentException 参数形态错误（空出牌、重复牌、编号越界）
     */
    public static Optional<CardPattern> validate(List<Integer> hand, List<Integer> played, CardPattern previous) {
        Optional<CardPattern> parsed = CardPattern.parse(played);
        if (parsed.isEmpty() || !holds(hand, played)) {
            return Optional.empty();
        }
        return parsed.get().beats(previous) ? parsed : Optional.empty();
    }

    /**
     * 手牌里是否确实有这些牌（按张数，不按引用）。
     *
     * @param hand   手牌
     * @param played 待检查的牌
     * @return 是否全部持有
     */
    public static boolean holds(List<Integer> hand, List<Integer> played) {
        Map<Integer, Integer> available = new HashMap<>();
        for (int id : hand) {
            available.merge(id, 1, Integer::sum);
        }
        for (int id : played) {
            Integer left = available.get(id);
            if (left == null || left == 0) {
                return false;
            }
            available.put(id, left - 1);
        }
        return true;
    }

    /**
     * 给出最小的一手合法出牌。
     *
     * @param hand     手牌
     * @param previous 上一手；{@code null} 表示自由出牌
     * @return 牌列表；没有可出的牌时为空（此时只能「过」）
     */
    public static Optional<List<Integer>> smallestBeating(List<Integer> hand, CardPattern previous) {
        List<List<Integer>> candidates = suggest(hand, previous, 1);
        return candidates.isEmpty() ? Optional.empty() : Optional.of(candidates.get(0));
    }

    /**
     * 给出若干手合法出牌，从小到大排列（炸弹 / 王炸排最后）。
     *
     * @param hand     手牌
     * @param previous 上一手；{@code null} 表示自由出牌（返回各牌型的最小一手）
     * @param limit    最多返回几手（{@code <= 0} 视为 1）
     * @return 牌列表（每手是一组牌）
     */
    public static List<List<Integer>> suggest(List<Integer> hand, CardPattern previous, int limit) {
        int max = Math.max(1, limit);
        Map<Integer, List<Integer>> byRank = new TreeMap<>();
        for (int id : hand) {
            byRank.computeIfAbsent(new Card(id).rank(), r -> new ArrayList<>()).add(id);
        }
        byRank.values().forEach(Collections::sort);

        List<CardPattern> found = new ArrayList<>();
        // 单 / 对 / 三 / 炸
        for (Map.Entry<Integer, List<Integer>> e : byRank.entrySet()) {
            List<Integer> cards = e.getValue();
            for (int size = 1; size <= Math.min(4, cards.size()); size++) {
                add(found, cards.subList(0, size));
            }
        }
        // 王炸
        if (byRank.containsKey(Card.SMALL_JOKER_RANK) && byRank.containsKey(Card.BIG_JOKER_RANK)) {
            add(found, List.of(byRank.get(Card.SMALL_JOKER_RANK).get(0), byRank.get(Card.BIG_JOKER_RANK).get(0)));
        }
        // 顺子 / 连对
        for (int len = 12; len >= 5; len--) {
            runs(byRank, 1, len).forEach(run -> add(found, run));
        }
        for (int len = 10; len >= 3; len--) {
            runs(byRank, 2, len).forEach(run -> add(found, run));
        }
        // 三带一 / 三带二 / 四带二
        for (Map.Entry<Integer, List<Integer>> e : byRank.entrySet()) {
            List<Integer> cards = e.getValue();
            if (cards.size() >= 3) {
                add(found, concat(cards.subList(0, 3), smallestGroups(byRank, e.getKey(), 1, 1)));
                add(found, concat(cards.subList(0, 3), smallestGroups(byRank, e.getKey(), 2, 1)));
            }
            if (cards.size() == 4) {
                add(found, concat(cards, smallestGroups(byRank, e.getKey(), 1, 2)));
            }
        }
        // 飞机（连续三张，不带 / 带单 / 带对）
        List<Integer> tripleRanks = new ArrayList<>();
        byRank.forEach((rank, cards) -> {
            if (cards.size() >= 3 && rank <= CardPattern.MAX_SEQUENCE_RANK) {
                tripleRanks.add(rank);
            }
        });
        for (int start = 0; start < tripleRanks.size(); start++) {
            List<Integer> core = new ArrayList<>();
            for (int i = start; i < tripleRanks.size(); i++) {
                int rank = tripleRanks.get(i);
                if (rank != tripleRanks.get(start) + (i - start)) {
                    break;
                }
                core.addAll(byRank.get(rank).subList(0, 3));
                int k = i - start + 1;
                if (k >= 2) {
                    add(found, core);
                    add(found, concat(core, smallestGroups(byRank, -1, 1, k)));
                    add(found, concat(core, smallestGroups(byRank, -1, 2, k)));
                }
            }
        }

        return found.stream()
                .filter(p -> previous == null || p.beats(previous))
                .sorted(Comparator
                        .comparing(CardPattern::bomb)
                        .thenComparingInt(CardPattern::rank)
                        .thenComparingInt(CardPattern::cardCount))
                .limit(max)
                .map(CardPattern::cards)
                .toList();
    }

    // ---------------------------------------------------------------- 内部

    private static void add(List<CardPattern> found, List<Integer> cards) {
        if (cards.isEmpty()) {
            return;
        }
        try {
            CardPattern.parse(cards).ifPresent(p -> {
                // 去重：同类型同点数同张数只留一手。
                boolean exists = found.stream().anyMatch(o -> o.type() == p.type()
                        && o.rank() == p.rank() && o.cardCount() == p.cardCount());
                if (!exists) {
                    found.add(p);
                }
            });
        } catch (IllegalArgumentException ignored) {
            // 候选里有重复牌（构造错误），跳过即可。
        }
    }

    /** 连续 {@code len} 组、每组至少 {@code perRank} 张的牌，每个起点一手。 */
    private static List<List<Integer>> runs(Map<Integer, List<Integer>> byRank, int perRank, int len) {
        List<List<Integer>> out = new ArrayList<>();
        List<Integer> ranks = new ArrayList<>(byRank.keySet());
        for (int start = 0; start + len <= ranks.size(); start++) {
            List<Integer> cards = new ArrayList<>();
            boolean ok = true;
            for (int i = start; i < start + len; i++) {
                int rank = ranks.get(i);
                if (rank != ranks.get(start) + (i - start) || rank > CardPattern.MAX_SEQUENCE_RANK
                        || byRank.get(rank).size() < perRank) {
                    ok = false;
                    break;
                }
                cards.addAll(byRank.get(rank).subList(0, perRank));
            }
            if (ok) {
                out.add(cards);
            }
        }
        return out;
    }

    /**
     * 从手牌里挑最小的 {@code groups} 组、每组 {@code size} 张、且不属于 {@code excludeRank} 的牌。
     *
     * <p>先拿「恰好 size 张」的组（孤张 / 对子优先），不够再拆更大的组，尽量不先拆炸弹。
     *
     * @param excludeRank 排除的点数；{@code -1} 表示不排除
     */
    private static List<Integer> smallestGroups(Map<Integer, List<Integer>> byRank, int excludeRank,
                                                int size, int groups) {
        List<List<Integer>> exact = new ArrayList<>();
        List<List<Integer>> larger = new ArrayList<>();
        for (Map.Entry<Integer, List<Integer>> e : byRank.entrySet()) {
            if (e.getKey() == excludeRank || e.getValue().size() < size) {
                continue;
            }
            List<Integer> group = e.getValue().subList(0, size);
            if (e.getValue().size() == size) {
                exact.add(group);
            } else {
                larger.add(group);
            }
        }
        List<Integer> out = new ArrayList<>();
        for (List<List<Integer>> pool : List.of(exact, larger)) {
            for (List<Integer> group : pool) {
                if (out.size() / size >= groups) {
                    break;
                }
                out.addAll(group);
            }
        }
        return out.size() == size * groups ? out : List.of();
    }

    private static List<Integer> concat(List<Integer> a, List<Integer> b) {
        List<Integer> out = new ArrayList<>(a.size() + b.size());
        out.addAll(a);
        out.addAll(b);
        return out;
    }
}
