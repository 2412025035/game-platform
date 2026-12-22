package com.zyd.game.gameserver.module.doudizhu;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.zyd.game.doudizhu.CardPattern;
import com.zyd.game.doudizhu.Deck;

/**
 * <b>一局斗地主的局面</b>：手牌、叫分、地主、轮次、桌面上一手牌。
 *
 * <h2>为什么它是独立对象、挂在房间状态槽上</h2>
 * {@code GameHandler} 的实例被同类型的所有房间共用（见 {@code GameHandler} 的约定），
 * 任何「这局的牌」都不能存在 handler 的字段里。局面必须随房间走：
 * 由 {@code Room} 经 {@code GameContext#state()} 提供每房一份的槽。
 *
 * <h2>为什么叫分要「一人一轮、可以重复叫到最高」</h2>
 * 标准玩法是每人依次叫一次，最高者当地主；三人全不叫则重发。
 * 这里依次记录每个座位的分数，取最高者；并列最高（不可能，因为必须严格更高才接受）不会出现。
 *
 * <p><b>可变</b>：只在房间串行上下文里改，不跨线程。
 */
final class DdzRound {

    /** 每人的手牌（可变，出牌时移除）。 */
    private final List<List<Integer>> hands;
    /** 底牌。 */
    private final List<Integer> bottom;
    /** 每个座位叫的分；-1 表示还没轮到他。 */
    private final int[] bids = new int[3];
    /** 每个座位这局是否已行动（叫分 / 出牌）。 */
    private final boolean[] acted = new boolean[3];
    private final int[] handCounts = new int[3];

    private int landlordSeat = -1;
    private int firstBidder;
    private int currentBidTurn;
    private int highestBid;
    private int highestBidder = -1;
    private int bidTurnsTaken;

    private int turnSeat;
    private CardPattern tablePattern;
    private int tableSeat = -1;
    private List<Integer> tableCards = List.of();
    private int passesInTrick;
    private int bombs;
    private boolean finished;
    private int winnerSeat = -1;
    private boolean landlordWon;

    private DdzRound(List<List<Integer>> hands, List<Integer> bottom) {
        this.hands = new ArrayList<>(3);
        for (List<Integer> hand : hands) {
            this.hands.add(new ArrayList<>(hand));
        }
        this.bottom = new ArrayList<>(bottom);
        for (int seat = 0; seat < 3; seat++) {
            bids[seat] = -1;
            handCounts[seat] = this.hands.get(seat).size();
        }
    }

    /**
     * 发牌并开局。
     *
     * @param shuffled 洗好的 54 张牌
     * @param firstBidder 第一个叫分的座位
     * @return 局面（已发牌，等待叫分）
     */
    static DdzRound deal(List<Integer> shuffled, int firstBidder) {
        Deck.Deal deal = Deck.deal(shuffled, 3, 17);
        DdzRound round = new DdzRound(deal.hands(), deal.bottom());
        for (List<Integer> hand : round.hands) {
            Collections.sort(hand);
        }
        round.firstBidder = firstBidder;
        round.currentBidTurn = firstBidder;
        return round;
    }

    // ---------------------------------------------------------------- 只读

    List<Integer> hand(int seat) {
        return Collections.unmodifiableList(hands.get(seat));
    }

    int handCount(int seat) {
        return handCounts[seat];
    }

    List<Integer> bottom() {
        return Collections.unmodifiableList(bottom);
    }

    int landlordSeat() {
        return landlordSeat;
    }

    int turnSeat() {
        return turnSeat;
    }

    int currentBidTurn() {
        return currentBidTurn;
    }

    /** 本轮第一个叫分的座位（全员不叫时从这里轮换重发）。 */
    int firstBidder() {
        return firstBidder;
    }

    int highestBid() {
        return highestBid;
    }

    int highestBidder() {
        return highestBidder;
    }

    int bidTurnsTaken() {
        return bidTurnsTaken;
    }

    boolean hasBid(int seat) {
        return bids[seat] >= 0;
    }

    int bid(int seat) {
        return bids[seat];
    }

    boolean acted(int seat) {
        return acted[seat];
    }

    CardPattern tablePattern() {
        return tablePattern;
    }

    int tableSeat() {
        return tableSeat;
    }

    List<Integer> tableCards() {
        return tableCards;
    }

    int bombs() {
        return bombs;
    }

    boolean finished() {
        return finished;
    }

    int winnerSeat() {
        return winnerSeat;
    }

    boolean landlordWon() {
        return landlordWon;
    }

    boolean bidding() {
        return landlordSeat < 0;
    }

    // ---------------------------------------------------------------- 叫分

    /**
     * 叫分。
     *
     * @param seat  座位
     * @param score 1–3，或 0 表示不叫
     * @return 是否接受（拒绝的原因由调用方判断：不是他的轮、分数不够高）
     */
    boolean bid(int seat, int score) {
        if (bidding() && seat == currentBidTurn) {
            bids[seat] = score;
            acted[seat] = true;
            bidTurnsTaken++;
            if (score > highestBid) {
                highestBid = score;
                highestBidder = seat;
            }
            if (score == 3 || bidTurnsTaken == 3) {
                finishBidding();
            } else {
                currentBidTurn = next(seat);
            }
            return true;
        }
        return false;
    }

    /** 叫分结束：最高者当地主并拿底牌；全员不叫时地主保持 -1（调用方重发）。 */
    private void finishBidding() {
        if (highestBidder < 0) {
            return;
        }
        landlordSeat = highestBidder;
        hands.get(landlordSeat).addAll(bottom);
        Collections.sort(hands.get(landlordSeat));
        handCounts[landlordSeat] = hands.get(landlordSeat).size();
        turnSeat = landlordSeat;
    }

    // ---------------------------------------------------------------- 出牌

    /**
     * 出牌。
     *
     * @param seat 座位
     * @param cards 打出的牌
     * @return 是否接受（牌型非法 / 压不住 / 没有这些牌都由调用方先校验）
     */
    boolean play(int seat, List<Integer> cards, CardPattern pattern) {
        List<Integer> hand = hands.get(seat);
        List<Integer> remaining = new ArrayList<>(hand);
        for (int id : cards) {
            if (!remaining.remove(Integer.valueOf(id))) {
                return false;
            }
        }
        hand.clear();
        hand.addAll(remaining);
        handCounts[seat] = hand.size();
        tableSeat = seat;
        tableCards = List.copyOf(cards);
        tablePattern = pattern;
        passesInTrick = 0;
        if (pattern.bomb()) {
            bombs++;
        }
        acted[seat] = true;
        if (hand.isEmpty()) {
            finished = true;
            winnerSeat = seat;
            landlordWon = seat == landlordSeat;
            return true;
        }
        turnSeat = next(seat);
        return true;
    }

    /**
     * 过牌。
     *
     * @param seat 座位
     * @return 是否接受（自由出牌时不能过）
     */
    boolean pass(int seat) {
        if (tablePattern == null) {
            return false;
        }
        acted[seat] = true;
        passesInTrick++;
        if (passesInTrick >= 2) {
            // 其余两家都过：出牌权回到最后出牌的人，桌面清空（新一轮自由出牌）。
            passesInTrick = 0;
            tablePattern = null;
            tableCards = List.of();
            turnSeat = tableSeat;
            tableSeat = -1;
            return true;
        }
        turnSeat = next(seat);
        return true;
    }

    /** 下一个座位（三人环）。 */
    static int next(int seat) {
        return (seat + 1) % 3;
    }

    /** 叫分结束了吗（地主已定）。 */
    boolean biddingDone() {
        return landlordSeat >= 0;
    }

    /** 当前叫分是否已经打完但无人叫（需要重发）。 */
    boolean nobodyBid() {
        return bidTurnsTaken >= 3 && highestBidder < 0;
    }
}
