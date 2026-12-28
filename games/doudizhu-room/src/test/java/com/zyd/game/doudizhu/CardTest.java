package com.zyd.game.doudizhu;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Test;

/**
 * {@link Card} 的编号换算。
 *
 * <p>牌是整数编码，点数是顺子「连续」的唯一依据，错一位不会编译失败，只会让某条顺子
 * 永远识别不出来。这里锁住边界：3、A、2、小王、大王。
 */
public class CardTest {

    @Test
    public void rankOfEveryCardIsInExpectedOrder() {
        // 同一点数的四张花色点数相同。
        for (int suit = 0; suit < 4; suit++) {
            assertEquals(3, new Card(suit * 13).rank());
            assertEquals(15, new Card(suit * 13 + 12).rank());
        }
        assertEquals(Card.SMALL_JOKER_RANK, new Card(52).rank());
        assertEquals(Card.BIG_JOKER_RANK, new Card(53).rank());
    }

    @Test
    public void ranksAreMonotonicFromThreeToBigJoker() {
        int previous = 0;
        for (int id = 0; id < 13; id++) {
            int rank = new Card(id).rank();
            assertTrue("点数必须随牌面顺序递增", rank > previous);
            previous = rank;
        }
        assertTrue(new Card(52).rank() > previous);
        assertTrue(new Card(53).rank() > new Card(52).rank());
    }

    @Test
    public void jokersHaveNoSuit() {
        assertEquals(-1, new Card(52).suit());
        assertEquals(-1, new Card(53).suit());
        assertEquals(0, new Card(0).suit());
        assertEquals(3, new Card(39).suit());
    }

    @Test
    public void outOfRangeIsRejected() {
        try {
            new Card(54);
            throw new AssertionError("编号 54 必须被拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("54"));
        }
    }

    @Test
    public void namesCoverSuitsAndJokers() {
        assertEquals("♠3", new Card(0).name());
        assertEquals("♦2", new Card(51).name());
        assertEquals("小王", new Card(52).name());
        assertEquals("大王", new Card(53).name());
        assertEquals(List.of(52, 53), List.of(new Card(52).id(), new Card(53).id()));
    }
}
