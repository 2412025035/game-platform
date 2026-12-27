package com.zyd.game.gameserver.module.match;

import com.zyd.game.gameserver.peer.PeerOperations;

import java.util.Objects;
import java.util.function.Supplier;

import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.gameserver.module.room.PeerRoomPushOperation;
import com.zyd.game.gameserver.peer.PeerOperations;
import com.zyd.game.rpc.match.MatchCalls;
import com.zyd.game.rpc.match.MatchFoundCodec;
import com.zyd.game.rpc.match.MatchFoundNotice;
import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerResult;

/**
 * <b>匹配结果的入站操作</b>（通道 C，事件名 {@code match.found}）：把跨服匹配单元的桌结果
 * 交给 {@link MatchFlowService#onMatchFound} 建房并推 {@code 2_103}。
 *
 * <p><b>为什么入站恒回 OK</b>：通道 C 是可丢通知（跨服不重试、不等结论）。载荷不合法 / 目标用户
 * 缺失 / 流程异常都只记日志，回 OK 免得跨服日志里多一条无意义的「推送被拒」。
 *
 * <p><b>必须在 {@code PeerService} 启动之前登记</b>（与 {@link PeerRoomPushOperation} 同约束）。
 */
public final class PeerMatchOperation {

    private PeerMatchOperation() {
    }

    /** 登记入站操作（由 {@code MatchExtension} 在启动期调用）。 */
    public static void register(Supplier<MatchFlowService> service) {
        Objects.requireNonNull(service, "service");
        PeerOperations.register(MatchCalls.MATCH_FOUND_EVENT,
                call -> handle(call, service.get()));
    }

    /**
     * 处理一次 {@code match.found}。
     *
     * @param call    调用（上下文带 {@code crossserver.userId}）
     * @param service 匹配流程服务；{@code null} 时直接丢弃
     * @return 恒为 OK（空载荷）
     */
    static PeerResult handle(PeerCall call, MatchFlowService service) {
        long userId = PeerRoomPushOperation.userIdOf(call);
        if (userId <= 0 || service == null) {
            return PeerResult.of(new byte[0]);
        }
        try {
            MatchFoundNotice notice = new MatchFoundCodec().decode(call.payload());
            service.onMatchFound(notice, userId);
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<PeerMatchOperation> 处理 match.found 失败 userId={} error={}",
                    userId, e.toString());
        }
        return PeerResult.of(new byte[0]);
    }
}
