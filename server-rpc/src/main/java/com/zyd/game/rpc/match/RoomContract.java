package com.zyd.game.rpc.match;

import com.zyd.game.rpc.peer.contract.PeerContract;

/**
 * <b>跨服房间契约</b>：{@code room.enter}。
 *
 * <p><b>谁调用</b>：游戏服收到玩家的 {@code 2_1}（加入 / 重连）时，若目标房间在跨服，
 * 把座位意图送到 {@code ddz-room} unit。房间实例只在跨服分片 actor 里，游戏服不碰房间状态。
 *
 * <p><b>为什么只有一个方法</b>：进房之后的对局命令（出牌、叫分）走房间自己的 {@code 3_*} 命令通道，
 * 本契约只负责「把玩家放进座位 / 恢复重连」这一件事。
 */
@PeerContract("room")
public interface RoomContract {

    /** 进入 / 重连一个跨服房间；幂等。 */
    RoomEnterReply enter(RoomEnterRequest request);
}
