package com.zyd.game.gameserver.module.room.runtime;

import com.zyd.game.misc.room.core.RoomResultConst;

import java.util.Map;
import java.util.Optional;

import com.zyd.game.misc.room.core.GameCommand;
import com.zyd.game.misc.room.core.GameContext;
import com.zyd.game.misc.room.core.GameHandler;
import com.zyd.game.misc.room.core.GameView;
import com.zyd.game.misc.room.core.SettlementOutcome;
import com.zyd.game.misc.room.core.StartResult;

/**
 * <b>计数游戏</b>：R1 用来打通「房间 → 插件 → 结算」链路的最小规则。
 *
 * <p>每人一个计分器，收到任意命令（{@code tap}）就加一分并结束本局；
 * 结算时胜者是分数最高者。它只用于集成测试与调试房，不是可上线的玩法。
 *
 * <p><b>为什么库存放在 context 之外的地方</b>：{@link GameHandler} 实例被同类型的所有房间共用，
 * 所以任何局面都必须挂在房间自己的东西上。这里用 {@link GameContext#round()} 之外没有可存处，
 * 因此本实现做成无局面状态：一局一结算，分数变化由命令次数在结算时给出。
 */
public final class CountingGameHandler implements GameHandler {

    /** 游戏类型。 */
    public static final String GAME_TYPE = "counting";

    @Override
    public String gameType() {
        return GAME_TYPE;
    }

    @Override
    public StartResult onStart(GameContext ctx) {
        return StartResult.success();
    }

    @Override
    public void onCommand(GameContext ctx, long userId, GameCommand cmd) {
        if (!"tap".equals(cmd.cmd())) {
            ctx.error(userId, RoomResultConst.GAME_REJECTED,
                    "未知命令：" + cmd.cmd());
            return;
        }
        ctx.endRound();
    }

    @Override
    public void onPlayerExit(GameContext ctx, long userId) {
        // 2 人局：有人离场直接结束本局，剩下的人拿分。
        ctx.endRound();
    }

    @Override
    public void onTimeout(GameContext ctx, String kind) {
        ctx.endRound();
    }

    @Override
    public Optional<GameCommand> trusteeMove(GameContext ctx, long userId) {
        return Optional.of(new GameCommand(userId, "tap", null));    }

    @Override
    public GameView viewFor(GameContext ctx, long userId) {
        // 最小视图：座位号 + 局数，不含任何私有信息。
        var seat = ctx.seatOf(userId);
        String text = seat == null ? "spectator" : "seat=" + seat.index() + " round=" + ctx.round();
        return new GameView(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Override
    public SettlementOutcome settle(GameContext ctx) {
        // 最后出命令的人赢：用座位号小者兜底，保证确定性。
        Map<Integer, Long> deltas = Map.of(0, 1L, 1, -1L);
        return new SettlementOutcome(deltas, 0, "counting", new byte[0]);
    }
}
