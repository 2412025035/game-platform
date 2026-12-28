package com.zyd.game.gameserver.module.room;

import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.gameserver.crossserver.CrossServerRouterGateway;
import com.zyd.game.gameserver.crossserver.CrossServerRouterGateway.Route;
import com.zyd.game.rpc.match.CrossResultCodes;
import com.zyd.game.rpc.match.RoomCalls;
import com.zyd.game.rpc.match.RoomCommandReply;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerStatus;
import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * 游戏服访问跨服房间的公共 RPC 客户端：统一编码、路由代次、传输和应用错误翻译。
 * 只应在会话虚拟线程或业务虚拟线程上同步调用。
 */
public final class RoomCrossClient {

    /** 当前路由表中的房间租约代次。 */
    public long leaseEpoch(CrossServerRouterGateway gateway, int zoneId) {
        return gateway == null ? 0L
                : gateway.route(RoomCalls.PURPOSE, zoneId).map(Route::ownerEpoch).orElse(0L);
    }

    /**
     * 发起一次语义操作并解码 {@link RoomCommandReply}。传输或解码失败返回失败应答，不抛异常。
     */
    public RoomCommandReply call(String caller, CrossServerRouterGateway gateway, int zoneId,
                                 String operation, PeerMethodCodec codec, Object request) {
        byte[] payload;
        try {
            payload = codec.encodeRequest(new Object[] {request});
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<{}> 编码跨服请求失败 operation={} error={}",
                    caller, operation, e.toString());
            return new RoomCommandReply(false, CrossResultCodes.COMMAND_FAILED);
        }
        PeerCallReply reply = gateway.call(RoomCalls.PURPOSE, zoneId, operation, payload);
        if (reply.status() != PeerStatus.OK) {
            EngineLogger.defaultLog.warn("<{}> 跨服调用失败 operation={} zoneId={} status={} reason={}",
                    caller, operation, zoneId, reply.status(), reply.reason());
            return new RoomCommandReply(false, CrossResultCodes.ROOM_BUSY);
        }
        try {
            return (RoomCommandReply) codec.decodeReply(reply.payload());
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<{}> 解码跨服应答失败 operation={} zoneId={} error={}",
                    caller, operation, zoneId, e.toString());
            return new RoomCommandReply(false, CrossResultCodes.COMMAND_FAILED);
        }
    }
}
