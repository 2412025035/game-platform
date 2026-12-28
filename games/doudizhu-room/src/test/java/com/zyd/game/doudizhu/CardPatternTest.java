package com.zyd.game.doudizhu;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.Test;

/**
 * {@link CardPattern}：每种牌型的识别与压牌比较。
 *
 * <h2>为什么用例按牌型分组</h2>
 * 识别是一个「先判特殊、再判普通」的长分支，漏掉一条的表现是：某手牌被当成另一种牌型
 * （例如三带一被当成炸弹），而比较仍然「能跑」。所以每组既断言 {@code type}，
 * 也断言它压不压得住同类的上一手。
 *
 * <p>牌编号约定：{@code id = suit*13 + (rank-3)}，所以某点数的第一张是 {@code (rank-3)}。
 */
public class CardPatternTest {

    /** 某点数的第 {@code n} 张（不同花色即不同的 n）。 */
    static int card(int rank, int n) {
        return (rank - 3) + n * 13;
    }

    static List<Integer> cards(int... ids) {
        List<Integer> list = new ArrayList<>();
        for (int id : ids) {
            list.add(id);
        }
        return list;
    }

    static CardPattern parse(int... ids) {
        Optional<CardPattern> parsed = CardPattern.parse(cards(ids));
        assertTrue("应识别为合法牌型: " + cards(ids), parsed.isPresent());
        return parsed.get();
    }

    static void assertInvalid(int... ids) {
        assertTrue("不应识别为合法牌型: " + cards(ids), CardPattern.parse(cards(ids)).isEmpty());
    }

    // ------------------------------------------------------------------ 简单牌型

    @Test
    public void singlePairTriple() {
        assertEquals(PatternType.SINGLE, parse(card(5, 0)).type());
        assertEquals(PatternType.PAIR, parse(card(5, 0), card(5, 1)).type());
        assertEquals(PatternType.TRIPLE, parse(card(5, 0), card(5, 1), card(5, 2)).type());
    }

    @Test
    public void tripleWithKickers() {
        assertEquals(PatternType.TRIPLE_SINGLE, parse(card(5, 0), card(5, 1), card(5, 2), card(9, 0)).type());
        assertEquals(PatternType.TRIPLE_PAIR,
                parse(card(5, 0), card(5, 1), card(5, 2), card(9, 0), card(9, 1)).type());
        // 三带二带的是两张不同的单，不是一对 → 非法。
        assertInvalid(card(5, 0), card(5, 1), card(5, 2), card(9, 0), card(7, 0));
    }

    // ------------------------------------------------------------------ 顺子 / 连对 / 飞机

    @Test
    public void straightBoundaries() {
        assertEquals(PatternType.STRAIGHT, parse(card(3, 0), card(4, 0), card(5, 0), card(6, 0), card(7, 0)).type());
        // 4 张不够长。
        assertInvalid(card(3, 0), card(4, 0), card(5, 0), card(6, 0));
        // 10 J Q K A 是最大顺子。
        assertEquals(PatternType.STRAIGHT,
                parse(card(10, 0), card(11, 0), card(12, 0), card(13, 0), card(14, 0)).type());
        // 2 不能进顺子。
        assertInvalid(card(11, 0), card(12, 0), card(13, 0), card(14, 0), card(15, 0));
        // 王不能进顺子。
        assertInvalid(card(11, 0), card(12, 0), card(13, 0), card(14, 0), 52);
        // 不连续。
        assertInvalid(card(3, 0), card(4, 0), card(5, 0), card(6, 0), card(8, 0));
    }

    @Test
    public void straightPairBoundaries() {
        assertEquals(PatternType.STRAIGHT_PAIR,
                parse(card(3, 0), card(3, 1), card(4, 0), card(4, 1), card(5, 0), card(5, 1)).type());
        // 两对不够。
        assertInvalid(card(3, 0), card(3, 1), card(4, 0), card(4, 1));
        // K-A-2 不行（2 不能进）。
        assertInvalid(card(13, 0), card(13, 1), card(14, 0), card(14, 1), card(15, 0), card(15, 1));
    }

    @Test
    public void planeWithAndWithoutKickers() {
        // 333 444
        assertEquals(PatternType.PLANE,
                parse(card(3, 0), card(3, 1), card(3, 2), card(4, 0), card(4, 1), card(4, 2)).type());
        // 333 444 + 两单
        assertEquals(PatternType.PLANE_SINGLE,
                parse(card(3, 0), card(3, 1), card(3, 2), card(4, 0), card(4, 1), card(4, 2),
                        card(9, 0), card(10, 0)).type());
        // 333 444 + 两对
        assertEquals(PatternType.PLANE_PAIR,
                parse(card(3, 0), card(3, 1), card(3, 2), card(4, 0), card(4, 1), card(4, 2),
                        card(9, 0), card(9, 1), card(10, 0), card(10, 1)).type());
        // 不连续的三张不能当飞机。
        assertInvalid(card(3, 0), card(3, 1), card(3, 2), card(5, 0), card(5, 1), card(5, 2));
    }

    // ------------------------------------------------------------------ 四带二 / 炸弹 / 王炸

    @Test
    public void fourWithTwo() {
        assertEquals(PatternType.FOUR_SINGLE,
                parse(card(5, 0), card(5, 1), card(5, 2), card(5, 3), card(9, 0), card(10, 0)).type());
        assertEquals(PatternType.FOUR_PAIR,
                parse(card(5, 0), card(5, 1), card(5, 2), card(5, 3), card(9, 0), card(9, 1),
                        card(10, 0), card(10, 1)).type());
        // 四张 + 三张同点 + 一张：不是「两对」。
        assertInvalid(card(5, 0), card(5, 1), card(5, 2), card(5, 3), card(9, 0), card(9, 1), card(9, 2), card(10, 0));
    }

    @Test
    public void bombAndRocket() {
        assertEquals(PatternType.BOMB, parse(card(5, 0), card(5, 1), card(5, 2), card(5, 3)).type());
        assertEquals(PatternType.ROCKET, parse(52, 53).type());
        // 一张王 + 一张普通牌不是对子。
        assertInvalid(52, card(5, 0));
    }

    @Test
    public void duplicateCardsAreRejectedAtParse() {
        try {
            CardPattern.parse(cards(card(5, 0), card(5, 0)));
            throw new AssertionError("同一张牌出现两次必须抛");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("两次"));
        }
    }

    // ------------------------------------------------------------------ 压牌

    @Test
    public void sameTypeSameCountNeedsHigherRank() {
        CardPattern low = parse(card(5, 0));
        CardPattern high = parse(card(9, 0));
        assertTrue(high.beats(low));
        assertFalse(low.beats(high));
        assertFalse("同点数压不住", parse(card(5, 1)).beats(low));
    }

    @Test
    public void differentTypeOrCountCannotBeat() {
        assertFalse(parse(card(5, 0), card(5, 1)).beats(parse(card(5, 0))));
        // 三带一比三张大，但不是同一牌型。
        assertFalse(parse(card(9, 0), card(9, 1), card(9, 2), card(3, 0))
                .beats(parse(card(5, 0), card(5, 1), card(5, 2))));
    }

    @Test
    public void bombBeatsEverythingNormalAndOnlyBiggerBombBeatsBomb() {
        CardPattern straight = parse(card(3, 0), card(4, 0), card(5, 0), card(6, 0), card(7, 0));
        CardPattern smallBomb = parse(card(5, 0), card(5, 1), card(5, 2), card(5, 3));
        CardPattern bigBomb = parse(card(9, 0), card(9, 1), card(9, 2), card(9, 3));
        CardPattern rocket = parse(52, 53);

        assertTrue(smallBomb.beats(straight));
        assertFalse(straight.beats(smallBomb));
        assertTrue(bigBomb.beats(smallBomb));
        assertFalse(smallBomb.beats(bigBomb));
        assertTrue(rocket.beats(bigBomb));
        assertFalse(bigBomb.beats(rocket));
        assertFalse("王炸压不住王炸", rocket.beats(rocket));
    }

    @Test
    public void freePlayAcceptsAnything() {
        assertTrue(parse(card(3, 0)).beats(null));
    }

    @Test
    public void straightComparesHighestRank() {
        CardPattern low = parse(card(3, 0), card(4, 0), card(5, 0), card(6, 0), card(7, 0));
        CardPattern high = parse(card(4, 0), card(5, 0), card(6, 0), card(7, 0), card(8, 0));
        assertEquals(7, low.rank());
        assertTrue(high.beats(low));
    }
}
