package com.zyd.game.doudizhu;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Map;

import org.junit.Test;

/**
 * {@link GameScorer}：叫分、炸弹倍数、春天与地主/农民的分账。
 *
 * <h2>为什么先断言「净和为零」</h2>
 * 分账写错（例如农民也拿两份）不会报错，只会让全服积分缓慢膨胀或缩水。
 * 每个用例都先查这条不变量，再查具体数字。
 */
public class GameScorerTest {

    private static long sum(Map<Integer, Long> deltas) {
        return deltas.values().stream().mapToLong(Long::longValue).sum();
    }

    @Test
    public void landlordWinsWithoutBomb() {
        Map<Integer, Long> deltas = GameScorer.settle(0, 2, 0, false, true);
        assertEquals(0L, sum(deltas));
        assertEquals(4L, deltas.get(0).longValue());
        assertEquals(-2L, deltas.get(1).longValue());
        assertEquals(-2L, deltas.get(2).longValue());
    }

    @Test
    public void farmersWin() {
        Map<Integer, Long> deltas = GameScorer.settle(1, 1, 0, false, false);
        assertEquals(0L, sum(deltas));
        assertEquals(-2L, deltas.get(1).longValue());
        assertEquals(1L, deltas.get(0).longValue());
        assertEquals(1L, deltas.get(2).longValue());
    }

    @Test
    public void eachBombDoublesEverything() {
        Map<Integer, Long> deltas = GameScorer.settle(0, 3, 2, false, true);
        // base = 3 × 2² = 12，地主 +24。
        assertEquals(24L, deltas.get(0).longValue());
        assertEquals(-12L, deltas.get(1).longValue());
    }

    @Test
    public void springDoublesAgain() {
        Map<Integer, Long> deltas = GameScorer.settle(0, 1, 0, true, true);
        // base = 1 × 2 = 2，地主 +4。
        assertEquals(4L, deltas.get(0).longValue());
    }

    @Test
    public void invalidBidIsRejected() {
        for (int bid : new int[] {0, 4}) {
            try {
                GameScorer.settle(0, bid, 0, false, true);
                throw new AssertionError("叫分 " + bid + " 必须被拒绝");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains(String.valueOf(bid)));
            }
        }
    }
}
