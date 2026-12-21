package com.zyd.game.doudizhu;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Optional;

import org.junit.Test;

/**
 * {@link PlayValidator}：手牌持有校验与「最小可压牌」。
 *
 * <h2>为什么「持牌」单独测</h2>
 * 牌型合法但玩家手里没有这张牌，是改包 / 状态错位最常见的表现；漏掉这一个判断，
 * 客户端就能凭空出牌。提示的错误则相反：给出了一手自己凑不齐的牌，托管会卡死。
 */
public class PlayValidatorTest {

    private static final List<Integer> HAND = List.of(
            CardPatternTest.card(3, 0),
            CardPatternTest.card(3, 1),
            CardPatternTest.card(5, 0),
            CardPatternTest.card(5, 1),
            CardPatternTest.card(5, 2),
            CardPatternTest.card(9, 0),
            CardPatternTest.card(12, 0),
            CardPatternTest.card(12, 1),
            52,
            53);

    @Test
    public void mustHoldEveryCardPlayed() {
        assertTrue(PlayValidator.validate(HAND, List.of(CardPatternTest.card(3, 0)), null).isPresent());
        // 手里只有两张 3，第三张不在手上。
        assertTrue(PlayValidator.validate(HAND,
                List.of(CardPatternTest.card(3, 0), CardPatternTest.card(3, 1), CardPatternTest.card(3, 2)),
                null).isEmpty());
    }

    @Test
    public void mustBeatPrevious() {
        CardPattern previous = CardPattern.parse(List.of(CardPatternTest.card(12, 0))).orElseThrow();
        assertTrue("9 压不住 Q", PlayValidator.validate(HAND, List.of(CardPatternTest.card(9, 0)), previous).isEmpty());
        assertTrue(PlayValidator.validate(HAND, List.of(52), previous).isPresent());
        // 小王能压 2，但压不住大王。
        assertTrue(PlayValidator.validate(HAND, List.of(52),
                CardPattern.parse(List.of(CardPatternTest.card(15, 0))).orElseThrow()).isPresent());
        assertTrue(PlayValidator.validate(HAND, List.of(52),
                CardPattern.parse(List.of(53)).orElseThrow()).isEmpty());
    }

    @Test
    public void invalidShapeIsRejected() {
        assertTrue(PlayValidator.validate(HAND,
                List.of(CardPatternTest.card(3, 0), CardPatternTest.card(5, 0)), null).isEmpty());
    }

    @Test
    public void smallestBeatingPrefersLowestNormalPlay() {
        CardPattern previous = CardPattern.parse(List.of(CardPatternTest.card(3, 0), CardPatternTest.card(3, 1)))
                .orElseThrow();
        Optional<List<Integer>> move = PlayValidator.smallestBeating(HAND, previous);
        assertTrue(move.isPresent());
        CardPattern pattern = CardPattern.parse(move.get()).orElseThrow();
        assertEquals(PatternType.PAIR, pattern.type());
        assertEquals("手里比 33 大的最小对子是 55", 5, pattern.rank());
    }

    @Test
    public void suggestionFallsBackToBombWhenNothingElseBeats() {
        CardPattern previous = CardPattern.parse(List.of(CardPatternTest.card(14, 0), CardPatternTest.card(14, 1)))
                .orElseThrow();
        Optional<List<Integer>> move = PlayValidator.smallestBeating(HAND, previous);
        assertTrue(move.isPresent());
        CardPattern pattern = CardPattern.parse(move.get()).orElseThrow();
        assertTrue("普通牌压不住 A 对，只能用炸弹 / 王炸", pattern.bomb());
    }

    @Test
    public void suggestionsAreAllLegalAndSorted() {
        CardPattern previous = CardPattern.parse(List.of(CardPatternTest.card(3, 0))).orElseThrow();
        List<List<Integer>> suggestions = PlayValidator.suggest(HAND, previous, 5);
        assertFalse(suggestions.isEmpty());
        assertTrue(suggestions.size() <= 5);
        int previousRank = 0;
        for (List<Integer> suggestion : suggestions) {
            CardPattern pattern = PlayValidator.validate(HAND, suggestion, previous).orElseThrow();
            assertTrue("建议必须递增", pattern.rank() >= previousRank);
            previousRank = pattern.rank();
        }
    }

    @Test
    public void noSuggestionWhenHandCannotBeat() {
        List<Integer> hand = List.of(CardPatternTest.card(3, 0));
        CardPattern previous = CardPattern.parse(List.of(CardPatternTest.card(14, 0))).orElseThrow();
        assertTrue(PlayValidator.smallestBeating(hand, previous).isEmpty());
    }

    @Test
    public void freePlaySuggestsLowestSingle() {
        Optional<List<Integer>> move = PlayValidator.smallestBeating(HAND, null);
        assertTrue(move.isPresent());
        assertEquals(1, move.get().size());
        assertEquals(3, new Card(move.get().get(0)).rank());
    }
}
