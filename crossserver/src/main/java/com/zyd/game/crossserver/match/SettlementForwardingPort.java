package com.zyd.game.crossserver.match;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;
import com.zyd.game.crossserver.CrossCommandIds;
import com.zyd.game.crossserver.CrossServerMetrics;
import com.zyd.game.crossserver.GameServerGateway;
import com.zyd.game.misc.room.core.SettlementFact;
import com.zyd.game.misc.room.runtime.RoomManager;
import com.zyd.game.misc.room.runtime.SettlementPort;
import com.zyd.game.rpc.settlement.SettlementApplyCodec;
import com.zyd.game.rpc.settlement.SettlementApplyRequest;
import com.zyd.game.rpc.settlement.SettlementCalls;

/**
 * <b>结算回源端口</b>：把房间产出的 {@link SettlementFact} 按座位拆成「每人一份」，经通道 B
 * 送回玩家所属游戏服入账。
 *
 * <h2>为什么走通道 B（实时动作）而不是通道 A（邮件）</h2>
 * 结算要的是<b>立刻入账</b>并拿到业务结论；邮件是「先送到、玩家后领」，它把一次结算
 * 拆成两次动作，附件又是物品文本，表达不了分数变化。通道 B 的应答能带结论，
 * 正好用来区分「已入账」与「重复投递命中」。
 *
 * <h2>幂等键</h2>
 * 每个玩家一份命令：{@code cross:ddz-settlement:<roundId>:<roomTypeId>:<userId>}
 * （见 {@link CrossCommandIds}）。重投、切主后的重复投递、RPC 超时重试都必须复用同一个键 ——
 * 换了键就等于允许重复加（减）分。接收方按 {@code (roundId, userId)} 判重。
 *
 * <h2>失败怎么办</h2>
 * <b>不阻塞房间</b>：房间已经进入结算阶段，回源失败不能让下一局开不了。失败只记日志，
 * 由对账补救（同一 {@code roundId} 重投是安全的，这正是幂等键存在的理由）。
 * 这里<b>不</b>把失败折成成功：日志里必须留下「没入账」这件事。
 *
 * <h2>为什么不用 zoneId 兜底</h2>
 * 找不到玩家的区服时不能用 0 或默认区去投：那会把分记到<b>另一个玩家</b>的分片上。
 * 宁可跳过并告警。
 *
 * <p><b>并发</b>：{@link #zoneOfUser} 是并发映射；本类无其它可变状态。
 */
final class SettlementForwardingPort implements SettlementPort {

    /** 事件名（监控大板的聚合键）：送达失败。 */
    static final String EVENT_FORWARD_FAILED = "settlement.forward.failed";

    /** 事件名：跳过（找不到区服 / 已被 Fence）。 */
    static final String EVENT_FORWARD_SKIPPED = "settlement.forward.skipped";

    /** 事件名：拿到明确结论。 */
    static final String EVENT_FORWARD_DONE = "settlement.forward.done";

    private final GameServerGateway gateway;

    private final Map<Long, Integer> zoneOfUser;

    private final LogSink logSink;

    private final BooleanSupplier fenced;

    /** 跨服指标出口（{@code null} = 不记）；用于 {@code settlement.forward{result}} 计数。 */
    private final CrossServerMetrics metrics;

    private final SettlementApplyCodec codec = new SettlementApplyCodec();

    /**
     * @param gateway    回源网关
     * @param zoneOfUser 玩家 → 区服（与推送共用同一份）
     * @param fenced     本代次是否已被 Fence（被 Fence 后不得再回源：旧实例可能已经落后）
     * @param logSink    日志出口
     */
    SettlementForwardingPort(GameServerGateway gateway, Map<Long, Integer> zoneOfUser,
                             BooleanSupplier fenced, LogSink logSink) {
        this(gateway, zoneOfUser, fenced, logSink, null);
    }

    /** 带跨服指标出口的装配（生产路径由 {@code DdzRoomUnit} 传入；{@code null} = 不记）。 */
    SettlementForwardingPort(GameServerGateway gateway, Map<Long, Integer> zoneOfUser,
                             BooleanSupplier fenced, LogSink logSink, CrossServerMetrics metrics) {
        this.gateway = gateway;
        this.zoneOfUser = zoneOfUser;
        this.fenced = fenced;
        this.logSink = logSink;
        this.metrics = metrics;
    }

    @Override
    public void settled(SettlementFact fact) {
        if (fenced.getAsBoolean()) {
            logSink.log(LogLevel.WARN, EVENT_FORWARD_SKIPPED,
                    Logs.fields("roundId", fact.roundId(), "reason", "fenced"));
            forwardOutcome("skipped");
            return;
        }
        for (SettlementFact.Participant participant : fact.participants()) {
            Integer zoneId = zoneOfUser.get(participant.userId());
            if (zoneId == null || zoneId <= 0) {
                logSink.log(LogLevel.WARN, EVENT_FORWARD_SKIPPED,
                        Logs.fields("roundId", fact.roundId(), "userId", participant.userId(),
                                "reason", "zone-unknown"));
                forwardOutcome("skipped");
                continue;
            }
            forward(fact, participant, zoneId);
        }
    }

    private void forward(SettlementFact fact, SettlementFact.Participant participant, int zoneId) {
        String commandId = commandId(fact, participant);
        SettlementApplyRequest request = new SettlementApplyRequest(fact.roundId(), fact.roomId(),
                fact.roomTypeId(), participant.userId(), participant.seat(), participant.scoreDelta(),
                fact.winnerSeat(), fact.summary(), fact.detail());
        CompletableFuture<byte[]> reply;
        try {
            reply = gateway.callUserAction(zoneId, participant.userId(), commandId,
                    SettlementCalls.OPERATION_APPLY, codec.encodeRequest(new Object[] {request}));
        } catch (RuntimeException e) {
            // 参数 / 路由问题：确定没发出去。记下并继续（不要因为一个人失败就不给其他人算）。
            logSink.log(LogLevel.WARN, EVENT_FORWARD_FAILED,
                    Logs.fields("roundId", fact.roundId(), "userId", participant.userId(),
                            "zoneId", zoneId, "error", String.valueOf(e.getMessage())));
            forwardOutcome("failed");
            return;
        }
        reply.whenComplete((payload, error) -> {
            if (error != null) {
                // 不知道结果：可能已经入账，也可能没有。接收方按同一 (roundId, userId) 判重，
                // 所以重投安全；这里只记录，不折成成功。
                logSink.log(LogLevel.WARN, EVENT_FORWARD_FAILED,
                        Logs.fields("roundId", fact.roundId(), "userId", participant.userId(),
                                "zoneId", zoneId, "error", String.valueOf(error.getMessage())));
                forwardOutcome("failed");
                return;
            }
            logSink.log(LogLevel.DEBUG, EVENT_FORWARD_DONE,
                    Logs.fields("roundId", fact.roundId(), "userId", participant.userId(),
                            "zoneId", zoneId, "bytes", payload == null ? 0 : payload.length));
            forwardOutcome("done");
        });
    }

    private void forwardOutcome(String result) {
        if (metrics != null) {
            metrics.settlementForward(result);
        }
    }

    /** 确定性幂等键：同一局同一玩家永远得到同一个字符串。 */
    static String commandId(SettlementFact fact, SettlementFact.Participant participant) {
        return CrossCommandIds.of("ddz-settlement", fact.roundId(), fact.roomTypeId(), participant.userId());
    }
}
