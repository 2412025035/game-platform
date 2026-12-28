package com.zyd.game.doudizhu;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.util.HashSet;
import java.util.List;

import org.junit.Test;

/**
 * {@link Deck}：一整副牌、洗牌、发牌。
 *
 * <h2>为什么洗牌也要测</h2>
 * 洗牌的错误不会报错，只会表现为「牌总是那几手」或「有人拿到重复的牌」。
 * 用固定种子的随机源断言可复现与无重复，再断言「不同种子结果不同」
 * （恒等的坏实现在第一条上完全看不出来）。
 */
public class DeckTest {

    @Test
    public void shuffledIsTheFullDeckWithoutDuplicates() {
        List<Integer> ids = Deck.shuffled(new java.util.Random(7));
        assertEquals(Card.DECK_SIZE, ids.size());
        assertEquals(Card.DECK_SIZE, new HashSet<>(ids).size());
        for (int id : ids) {
            assertTrue(id >= 0 && id < Card.DECK_SIZE);
        }
    }

    @Test
    public void sameSeedGivesSameOrderAndDifferentSeedsDiffer() {
        List<Integer> a = Deck.shuffled(new java.util.Random(7));
        List<Integer> b = Deck.shuffled(new java.util.Random(7));
        assertEquals(a, b);
        assertNotEquals("不同种子必须给出不同的洗牌结果（否则洗牌是恒等的）",
                a, Deck.shuffled(new java.util.Random(8)));
    }

    @Test
    public void dealGivesThreeHandsOfSeventeenAndThreeBottomCards() {
        Deck.Deal deal = Deck.deal(Deck.shuffled(new java.util.Random(7)), 3, 17);
        assertEquals(3, deal.hands().size());
        assertEquals(3, deal.bottom().size());
        HashSet<Integer> all = new HashSet<>(deal.bottom());
        for (List<Integer> hand : deal.hands()) {
            assertEquals(17, hand.size());
            all.addAll(hand);
        }
        assertEquals("发出去的牌加上底牌必须正好是一副牌", Card.DECK_SIZE, all.size());
    }

    @Test
    public void handsAreSorted() {
        Deck.Deal deal = Deck.deal(Deck.shuffled(new java.util.Random(7)), 3, 17);
        for (List<Integer> hand : deal.hands()) {
            for (int i = 1; i < hand.size(); i++) {
                assertTrue("手牌必须升序", hand.get(i - 1) <= hand.get(i));
            }
        }
    }

    @Test
    public void tooManyPlayersIsRejected() {
        try {
            Deck.deal(Deck.shuffled(new java.util.Random(7)), 4, 17);
            throw new AssertionError("4×17 超过一副牌，必须被拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("牌不够"));
        }
    }
}
