package com.zyd.game.gameserver.module.doudizhu;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;

import org.junit.Test;

import com.zyd.game.doudizhu.Card;
import com.zyd.game.doudizhu.CardPattern;
import com.zyd.game.doudizhu.Deck;
import com.zyd.game.doudizhu.PlayValidator;

/**
 * <b>单局局面推进</b>：发牌、叫分、地主拿底牌、出牌 / 过牌轮次、结束判定。
 *
 * <h2>为什么这些逻辑要在 {@link DdzRound} 上测而不是走整条房间链路</h2>
 * 它是纯内存状态机（没有推送、没有计时器、没有会话），用固定随机种子就能复现每一局的牌。
 * 整条链路的接线由 {@code DoudizhuRoomIntegrationTest} 覆盖，这里只锁规则推进的边界，
 * 失败时能直接指出是「叫分」还是「轮次」错了。
 */
public class DdzRoundTest {

    /** 固定种子发牌：可复现，且不是安全随机（用例不需要）。 */
    private static DdzRound deal(int firstBidder) {
        return DdzRound.deal(Deck.shuffled(new Random(11)), firstBidder);
    }

    @Test
    public void dealGivesThreeHandsOfSeventeenAndThreeBottomCards() {
        DdzRound round = deal(0);
        for (int seat = 0; seat < 3; seat++) {
            assertEquals(17, round.hand(seat).size());
            assertEquals(17, round.handCount(seat));
            List<Integer> hand = round.hand(seat);
            assertEquals("手牌必须升序", hand.stream().sorted().toList(), hand);
        }
        assertEquals(3, round.bottom().size());
        assertEquals(-1, round.landlordSeat());
        assertTrue(round.bidding());
        assertEquals(0, round.currentBidTurn());
    }

    @Test
    public void highestBidderBecomesLandlordAndTakesBottom() {
        DdzRound round = deal(0);
        assertTrue(round.bid(0, 1));
        assertTrue(round.bid(1, 2));
        assertTrue(round.bid(2, 0));
        assertEquals(1, round.landlordSeat());
        assertTrue(round.biddingDone());
        assertEquals("地主拿底牌后 20 张", 20, round.handCount(1));
        assertEquals("出牌权在地主", 1, round.turnSeat());
    }

    @Test
    public void bidOfThreeEndsBiddingImmediately() {
        DdzRound round = deal(1);
        assertTrue(round.bid(1, 3));
        assertEquals(1, round.landlordSeat());
        assertEquals(3, round.bid(1));
        assertEquals("叫 3 分后其他人不再叫", 1, round.bidTurnsTaken());
    }

    @Test
    public void nobodyBidsMeansRedeal() {
        DdzRound round = deal(0);
        round.bid(0, 0);
        round.bid(1, 0);
        round.bid(2, 0);
        assertTrue(round.bidding());
        assertTrue(round.nobodyBid());
        assertEquals(-1, round.landlordSeat());
    }

    @Test
    public void bidOnlyAcceptedOnTurnAndWhileBidding() {
        DdzRound round = deal(0);
        assertFalse("不是他的轮", round.bid(1, 1));
        assertTrue(round.bid(0, 1));
        assertTrue(round.bid(1, 2));
        assertTrue(round.bid(2, 3));
        assertFalse("叫分已结束", round.bid(0, 1));
    }

    @Test
    public void playRemovesCardsAndPassesTurn() {
        DdzRound round = landlordWithTurn(0);
        int seat = round.turnSeat();
        List<Integer> single = List.of(round.hand(seat).get(0));
        CardPattern pattern = CardPattern.parse(single).orElseThrow();
        assertTrue(round.play(seat, single, pattern));
        assertEquals(19, round.handCount(seat));
        assertEquals("轮到下一家", DdzRound.next(seat), round.turnSeat());
        assertEquals(single, round.tableCards());
    }

    @Test
    public void twoPassesClearTableAndReturnTurnToLastPlayer() {
        DdzRound round = landlordWithTurn(0);
        int leader = round.turnSeat();
        List<Integer> single = List.of(round.hand(leader).get(0));
        round.play(leader, single, CardPattern.parse(single).orElseThrow());

        assertTrue(round.pass(round.turnSeat()));
        assertTrue(round.pass(round.turnSeat()));

        assertEquals("两家都过：出牌权回到最后出牌者", leader, round.turnSeat());
        assertEquals("桌面清空，自由出牌", null, round.tablePattern());
        assertTrue(round.tableCards().isEmpty());
    }

    @Test
    public void cannotPassWhenLeading() {
        DdzRound round = landlordWithTurn(0);
        assertFalse("自由出牌时不能过", round.pass(round.turnSeat()));
    }

    @Test
    public void bombsAreCounted() {
        // 不赌某个种子恰好发到炸弹：换种子直到地主手里有四张同点数的牌。
        for (int seed = 0; seed < 200; seed++) {
            DdzRound round = landlordWithTurn(0, seed);
            int seat = round.turnSeat();
            List<Integer> bomb = findBomb(round.hand(seat));
            if (bomb.isEmpty()) {
                continue;
            }
            assertTrue(round.play(seat, bomb, CardPattern.parse(bomb).orElseThrow()));
            assertEquals(1, round.bombs());
            return;
        }
        throw new AssertionError("200 个种子下都没发到炸弹，用例前置条件失效");
    }

    /**
     * 整局模拟：每个回合用「最小可压牌，压不住就过」推进，必须能终止且恰好一人走完手牌。
     *
     * <p>它同时守住三条容易退化的不变量：轮次不会死循环、胜者的手牌为空、
     * 胜负标记与地主身份一致。
     */
    @Test
    public void fullRoundAlwaysTerminatesWithOneWinner() {
        DdzRound round = landlordWithTurn(0);
        int steps = 0;
        while (!round.finished()) {
            assertTrue("回合推进没有终止（可能轮次卡死）steps=" + steps, steps++ < 500);
            int seat = round.turnSeat();
            Optional<List<Integer>> move = PlayValidator.smallestBeating(round.hand(seat), round.tablePattern());
            if (move.isPresent()) {
                assertTrue(round.play(seat, move.get(), CardPattern.parse(move.get()).orElseThrow()));
            } else {
                assertTrue("压不住时必须能过", round.pass(seat));
            }
        }
        assertNotNull(round.winnerSeat());
        assertTrue("胜者手牌应为空", round.hand(round.winnerSeat()).isEmpty());
        assertEquals("胜负标记必须与地主身份一致", round.winnerSeat() == round.landlordSeat(), round.landlordWon());
    }

    // ---------------------------------------------------------------- 小工具

    /** 地主已定、轮到地主出牌的一局。 */
    private static DdzRound landlordWithTurn(int bidder) {
        return landlordWithTurn(bidder, 11);
    }

    private static DdzRound landlordWithTurn(int bidder, int seed) {
        DdzRound round = DdzRound.deal(Deck.shuffled(new Random(seed)), bidder);
        round.bid(bidder, 1);
        round.bid(DdzRound.next(bidder), 0);
        round.bid(DdzRound.next(DdzRound.next(bidder)), 0);
        assertEquals(bidder, round.landlordSeat());
        return round;
    }

    private static List<Integer> findBomb(List<Integer> hand) {
        for (int id : hand) {
            int rank = new Card(id).rank();
            List<Integer> same = new ArrayList<>();
            for (int other : hand) {
                if (new Card(other).rank() == rank) {
                    same.add(other);
                }
            }
            if (same.size() == 4) {
                return same;
            }
        }
        return List.of();
    }
}
