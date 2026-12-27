package com.zyd.game.gameserver.module.doudizhu;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.zyd.game.doudizhu.CardPattern;
import com.zyd.game.doudizhu.Deck;
import com.zyd.game.doudizhu.GameScorer;
import com.zyd.game.doudizhu.PlayValidator;
import com.zyd.game.misc.room.core.GameCommand;
import com.zyd.game.misc.room.core.GameContext;
import com.zyd.game.misc.room.core.GameHandler;
import com.zyd.game.misc.room.core.GameView;
import com.zyd.game.misc.room.core.RoomResultConst;
import com.zyd.game.misc.room.core.Seat;
import com.zyd.game.misc.room.core.SettlementOutcome;
import com.zyd.game.misc.room.core.StartResult;

import com.zyd.game.protobuf.support.Message;
import com.zyd.game.protobuf.support.MessageBytes;
import com.zyd.game.protobuf.support.ProtobufMessage;
/**
 * <b>斗地主房间插件</b>：把 {@link DdzRound} 的规则接到通用房间框架上。
 *
 * <h2>职责边界</h2>
 * <ul>
 *   <li><b>规则判断</b>在 {@code doudizhu} 模块（纯计算）：牌型、压牌、计分；</li>
 *   <li><b>局面与轮次</b>在本包：谁该叫分、谁该出牌、超时怎么办、给每个人下发什么；</li>
 *   <li><b>座位 / 阶段 / 计时器 / 结算落库</b>在通用房间框架：本类只经 {@link GameContext} 使用它们。</li>
 * </ul>
 *
 * <h2>每人只看得到自己的东西</h2>
 * {@link #viewFor} 对每个观察者单独投影：自己的手牌、自己的叫分；别人的手牌只有张数。
 * 底牌只有地主看得到。房间框架按观察者逐条下发（{@code 2_100}），这里不广播任何全量消息。
 *
 * <h2>无共享可变状态</h2>
 * 本实例被所有斗地主房间共用，局面一律存在 {@link GameContext#state()} 里
 * （每房一份），回调结束时不留在字段中。
 */
public final class DoudizhuHandler implements GameHandler {

    /** 游戏类型（与 {@code RoomType#gameType()} 一致）。 */
    public static final String GAME_TYPE = "doudizhu";

    /** 叫分超时的种类名。 */
    public static final String TIMEOUT_BID = "ddzBid";
    /** 出牌超时的种类名。 */
    public static final String TIMEOUT_PLAY = "ddzPlay";
    /** 斗地主固定三人一桌。 */
    public static final int SEATS = 3;

    /** 叫分阶段的超时（毫秒）。 */
    private final long bidTimeoutMs;
    /** 出牌阶段的超时（毫秒）。 */
    private final long playTimeoutMs;

    /**
     * @param bidTimeoutMs  叫分超时
     * @param playTimeoutMs 出牌超时
     */
    public DoudizhuHandler(long bidTimeoutMs, long playTimeoutMs) {
        if (bidTimeoutMs <= 0 || playTimeoutMs <= 0) {
            throw new IllegalArgumentException("超时必须为正: bid=" + bidTimeoutMs + " play=" + playTimeoutMs);
        }
        this.bidTimeoutMs = bidTimeoutMs;
        this.playTimeoutMs = playTimeoutMs;
    }

    @Override
    public String gameType() {
        return GAME_TYPE;
    }

    @Override
    public StartResult onStart(GameContext ctx) {
        if (ctx.seats().stream().filter(Seat::seated).count() != SEATS) {
            return StartResult.fail("seats");
        }
        beginDeal(ctx, (int) (ctx.random().nextInt(SEATS)));
        return StartResult.success();
    }

    /** 发牌并进入叫分（全员不叫时也走这里重发）。 */
    private void beginDeal(GameContext ctx, int firstBidder) {
        DdzRound round = DdzRound.deal(Deck.shuffled(ctx.random()), firstBidder);
        ctx.setState(round);
        pushDeal(ctx, round);
        armBidTimer(ctx);
        pushTurn(ctx, round);
    }

    @Override
    public void onCommand(GameContext ctx, long userId, GameCommand cmd) {
        DdzRound round = (DdzRound) ctx.state();
        if (round == null) {
            ctx.error(userId, RoomResultConst.GAME_REJECTED, "对局尚未开始");
            return;
        }
        int seat = seatOf(ctx, userId);
        if (seat < 0) {
            ctx.error(userId, RoomResultConst.NOT_YOUR_SEAT, "不在座位上");
            return;
        }
        switch (cmd.cmd()) {
            case DoudizhuCommands.BID -> handleBid(ctx, round, seat, userId,
                    decodeRequest(DoudizhuCommands.BID_REQ, cmd.payload()));
            case DoudizhuCommands.PLAY -> handlePlay(ctx, round, seat, userId,
                    decodeRequest(DoudizhuCommands.PLAY_REQ, cmd.payload()));
            case DoudizhuCommands.PASS -> handlePass(ctx, round, seat, userId);
            case DoudizhuCommands.HINT -> handleHint(ctx, round, seat, userId);
            default -> ctx.error(userId, RoomResultConst.GAME_REJECTED, "未知命令：" + cmd.cmd());
        }
    }

    /** 按协议描述符解析游戏请求字节；通用房间层不解析游戏内命令。 */
    private static Message decodeRequest(String message, byte[] payload) {
        return ProtobufMessage.create(messageClass(message), payload == null ? new byte[0] : payload);
    }

    // ---------------------------------------------------------------- 叫分

    private void handleBid(GameContext ctx, DdzRound round, int seat, long userId, Message request) {
        int score = request.getInt("score");
        if (score < 0 || score > 3) {
            pushError(ctx, userId, RoomResultConst.GAME_REJECTED, "叫分必须在 0–3");
            return;
        }
        if (!round.bidding()) {
            pushError(ctx, userId, RoomResultConst.ILLEGAL_PHASE, "叫分已结束");
            return;
        }
        if (seat != round.currentBidTurn()) {
            pushError(ctx, userId, RoomResultConst.GAME_REJECTED, "还没轮到你叫分");
            return;
        }
        if (score != 0 && score <= round.highestBid()) {
            pushError(ctx, userId, RoomResultConst.GAME_REJECTED, "叫分必须高于当前最高分");
            return;
        }
        round.bid(seat, score);
        if (round.nobodyBid()) {
            // 三人都不叫：重发（首叫者轮换）。
            beginDeal(ctx, DdzRound.next(round.firstBidder()));
            return;
        }
        if (round.biddingDone()) {
            pushDeal(ctx, round);
            armPlayTimer(ctx);
        } else {
            armBidTimer(ctx);
        }
        pushTurn(ctx, round);
    }

    // ---------------------------------------------------------------- 出牌 / 过牌 / 提示

    private void handlePlay(GameContext ctx, DdzRound round, int seat, long userId, Message request) {
        if (round.bidding() || round.finished()) {
            pushError(ctx, userId, RoomResultConst.ILLEGAL_PHASE, "现在不能出牌");
            return;
        }
        if (seat != round.turnSeat()) {
            pushError(ctx, userId, RoomResultConst.GAME_REJECTED, "还没轮到你出牌");
            return;
        }
        List<Integer> cards = new ArrayList<>();
        for (Integer id : request.<Integer>getList("cards")) {
            cards.add(id);
        }
        Optional<CardPattern> pattern = PlayValidator.validate(round.hand(seat), cards, round.tablePattern());
        if (pattern.isEmpty()) {
            // 只回给本人：不广播、不改变局面。
            pushError(ctx, userId, RoomResultConst.GAME_REJECTED, "牌型不合法或压不住");
            return;
        }
        round.play(seat, cards, pattern.get());
        pushPlayed(ctx, round, seat, cards, pattern.get(), false);
        afterMove(ctx, round);
    }

    private void handlePass(GameContext ctx, DdzRound round, int seat, long userId) {
        if (round.bidding() || round.finished()) {
            pushError(ctx, userId, RoomResultConst.ILLEGAL_PHASE, "现在不能过牌");
            return;
        }
        if (seat != round.turnSeat()) {
            pushError(ctx, userId, RoomResultConst.GAME_REJECTED, "还没轮到你");
            return;
        }
        if (!round.pass(seat)) {
            pushError(ctx, userId, RoomResultConst.GAME_REJECTED, "自由出牌时不能过");
            return;
        }
        // 两家都过之后桌面已清空，这一条就是「新一轮开始」。
        pushPlayed(ctx, round, seat, List.of(), null, round.tablePattern() == null);
        afterMove(ctx, round);
    }

    private void handleHint(GameContext ctx, DdzRound round, int seat, long userId) {
        if (round.bidding() || round.finished() || seat != round.turnSeat()) {
            pushError(ctx, userId, RoomResultConst.ILLEGAL_PHASE, "现在不能提示");
            return;
        }
        Optional<List<Integer>> move = PlayValidator.smallestBeating(round.hand(seat), round.tablePattern());
        Message response = ProtobufMessage.create(messageClass(DoudizhuCommands.HINT_RESP))
                .putInt("resultConst", 0)
                .putString("resultMsg", "")
                .putList("cards", move.orElse(List.of()));
        ctx.send(userId, DoudizhuCommands.HINT, response);
    }

    /** 出牌 / 过牌之后：结束、换人、重开一轮或继续计时。 */
    private void afterMove(GameContext ctx, DdzRound round) {
        if (round.finished()) {
            ctx.cancelTimer();
            ctx.endRound();
            return;
        }
        armPlayTimer(ctx);
        pushTurn(ctx, round);
    }

    // ---------------------------------------------------------------- 超时

    @Override
    public void onTimeout(GameContext ctx, String kind) {
        DdzRound round = (DdzRound) ctx.state();
        if (round == null || round.finished()) {
            return;
        }
        if (TIMEOUT_BID.equals(kind)) {
            // 叫分超时 = 不叫。
            int seat = round.currentBidTurn();
            long userId = ctx.seats().get(seat).userId();
            handleBid(ctx, round, seat, userId, ProtobufMessage.create(messageClass(DoudizhuCommands.BID_REQ)).putInt("score", 0));
            return;
        }
        // 出牌超时：托管代打（能压就出最小可压牌，否则过）。
        int seat = round.turnSeat();
        long userId = ctx.seats().get(seat).userId();
        Optional<List<Integer>> move = PlayValidator.smallestBeating(round.hand(seat), round.tablePattern());
        if (move.isPresent()) {
            handlePlay(ctx, round, seat, userId, ProtobufMessage.create(messageClass(DoudizhuCommands.PLAY_REQ)).putList("cards", move.get()));
        } else {
            handlePass(ctx, round, seat, userId);
        }
    }

    @Override
    public Optional<GameCommand> trusteeMove(GameContext ctx, long userId) {
        DdzRound round = (DdzRound) ctx.state();
        if (round == null || round.finished() || round.bidding()) {
            return Optional.empty();
        }
        int seat = seatOf(ctx, userId);
        if (seat != round.turnSeat()) {
            return Optional.empty();
        }
        return PlayValidator.smallestBeating(round.hand(seat), round.tablePattern())
                .map(cards -> new GameCommand(userId, DoudizhuCommands.PLAY, MessageBytes.encode(
                        ProtobufMessage.create(messageClass(DoudizhuCommands.PLAY_REQ)).putList("cards", cards))));
    }

    // ---------------------------------------------------------------- 离场 / 销毁

    @Override
    public void onPlayerExit(GameContext ctx, long userId) {
        // 三人局里少一个人就打不下去：直接结束本局，由结算收尾。
        DdzRound round = (DdzRound) ctx.state();
        if (round != null && !round.finished()) {
            ctx.endRound();
        }
    }

    @Override
    public void onDestroy(GameContext ctx) {
        ctx.setState(null);
    }

    // ---------------------------------------------------------------- 视图

    @Override
    public GameView viewFor(GameContext ctx, long userId) {
        DdzRound round = (DdzRound) ctx.state();
        int seat = seatOf(ctx, userId);
        if (round == null) {
            // 开局前（WAITING）没有局面：不依赖任何协议描述符，避免一次「准备」因为
            // 视图编码失败而整条操作失败。客户端在这个阶段只看 2_100 的座位表。
            return GameView.empty();
        }
        return encodeView(round, seat);
    }

    private GameView encodeView(DdzRound round, int seat) {
        ProtobufMessage view = ProtobufMessage.create(messageClass(DoudizhuCommands.VIEW_MSG))
                .putInt("seat", seat);
        if (seat >= 0) {
            view.putList("hand", round.hand(seat));
            if (seat == round.landlordSeat()) {
                view.putList("bottom", round.bottom());
            }
            view.putInt("myBid", round.hasBid(seat) ? round.bid(seat) : -1);
        } else {
            view.putInt("myBid", -1);
        }
        view.putInt("landlordSeat", round.landlordSeat());
        view.putString("stage", round.finished() ? "SETTLED" : round.bidding() ? "BIDDING" : "PLAYING");
        view.putInt("turnSeat", round.bidding() ? round.currentBidTurn() : round.turnSeat());
        view.putList("players", players(round));
        if (round.tablePattern() != null) {
            view.putMessage("table", table(round));
        }
        return new GameView(view.toDynamicMessage().toByteArray());
    }

    // ---------------------------------------------------------------- 结算

    @Override
    public SettlementOutcome settle(GameContext ctx) {
        DdzRound round = (DdzRound) ctx.state();
        if (round == null || !round.finished() || round.landlordSeat() < 0) {
            // 地主未定（开局前就中止，或中途全员离开）：没有可计分的胜负。
            return SettlementOutcome.none("aborted");
        }
        // 叫分至少 1（地主一定是叫过分的人）。
        int bid = Math.max(1, round.highestBid());
        Map<Integer, Long> deltas = GameScorer.settle(round.landlordSeat(), bid, round.bombs(), false,
                round.landlordWon());
        String summary = (round.landlordWon() ? "landlord" : "farmers") + " win bid=" + bid
                + " bombs=" + round.bombs();
        return new SettlementOutcome(deltas, round.winnerSeat(), summary, new byte[0]);
    }

    // ---------------------------------------------------------------- 推送

    private void pushDeal(GameContext ctx, DdzRound round) {
        for (int seat = 0; seat < SEATS; seat++) {
            long userId = ctx.seats().get(seat).userId();
            Message notify = ProtobufMessage.create(messageClass(DoudizhuCommands.DEAL_NOTIFY_MSG))
                    .putList("hand", round.hand(seat))
                    .putInt("landlordSeat", round.landlordSeat())
                    .putInt("seat", seat);
            if (seat == round.landlordSeat()) {
                notify.putList("bottom", round.bottom());
            }
            ctx.send(userId, DoudizhuCommands.DEAL_NOTIFY, notify);
        }
    }

    private void pushTurn(GameContext ctx, DdzRound round) {
        boolean bidding = round.bidding();
        int seat = bidding ? round.currentBidTurn() : round.turnSeat();
        long userId = ctx.seats().get(seat).userId();
        long deadline = ctx.nowMillis() + (bidding ? bidTimeoutMs : playTimeoutMs);
        Message notify = ProtobufMessage.create(messageClass(DoudizhuCommands.TURN_NOTIFY_MSG))
                .putInt("seat", seat)
                .putLong("deadlineMs", deadline)
                .putString("stage", bidding ? "BIDDING" : "PLAYING");
        if (!bidding && round.tablePattern() != null) {
            notify.putMessage("target", table(round));
        }
        ctx.send(userId, DoudizhuCommands.TURN_NOTIFY, notify);
    }

    private void pushPlayed(GameContext ctx, DdzRound round, int seat, List<Integer> cards, CardPattern pattern,
                            boolean newTrick) {
        Message notify = ProtobufMessage.create(messageClass(DoudizhuCommands.PLAYED_NOTIFY_MSG))
                .putInt("seat", seat)
                .putList("cards", cards)
                .putString("pattern", pattern == null ? "" : pattern.type().name())
                .putList("players", players(round))
                .putBool("newTrick", newTrick);
        for (int s = 0; s < SEATS; s++) {
            ctx.send(ctx.seats().get(s).userId(), DoudizhuCommands.PLAYED_NOTIFY, notify);
        }
    }

    private void pushError(GameContext ctx, long userId, int resultConst, String text) {
        ctx.send(userId, DoudizhuCommands.ERROR_NOTIFY, ProtobufMessage.create(messageClass(DoudizhuCommands.ERROR_NOTIFY_MSG))
                .putInt("resultConst", resultConst)
                .putString("resultMsg", text));
    }

    // ---------------------------------------------------------------- 小工具

    private List<Message> players(DdzRound round) {
        List<Message> list = new ArrayList<>(SEATS);
        for (int seat = 0; seat < SEATS; seat++) {
            list.add(ProtobufMessage.create(messageClass(DoudizhuCommands.PLAYER_VIEW_MSG))
                    .putInt("seat", seat)
                    .putInt("handCount", round.handCount(seat))
                    .putBool("landlord", seat == round.landlordSeat())
                    .putBool("acted", round.acted(seat)));
        }
        return list;
    }

    private Message table(DdzRound round) {
        return ProtobufMessage.create(messageClass(DoudizhuCommands.TABLE_PLAY_MSG))
                .putInt("seat", round.tableSeat())
                .putList("cards", round.tableCards())
                .putString("pattern", round.tablePattern() == null ? "" : round.tablePattern().type().name());
    }

    private void armBidTimer(GameContext ctx) {
        ctx.armTimer(bidTimeoutMs, TIMEOUT_BID);
    }

    private void armPlayTimer(GameContext ctx) {
        ctx.armTimer(playTimeoutMs, TIMEOUT_PLAY);
    }

    private static int seatOf(GameContext ctx, long userId) {
        Seat seat = ctx.seatOf(userId);
        return seat == null ? -1 : seat.index();
    }

    /** 消息全限定名（描述符池按 package + '.' + message 查）。 */
    static String messageClass(String message) {
        return DoudizhuHandler.class.getPackageName() + "." + message;
    }
}
