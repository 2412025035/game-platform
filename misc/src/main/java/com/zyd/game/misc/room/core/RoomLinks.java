package com.zyd.game.misc.room.core;

/**
 * 房间对外的副作用出口（由 runtime 层实现，见设计 §1）。
 *
 * <p>核心不认识网络与协议号：它只报告「发生了什么事件」，由 runtime 决定编码成哪条
 * {@code 2_*} 消息、按观察者投影下发。用例里用一个记录型实现即可断言行为。
 */
public interface RoomLinks {

    /**
     * 向一个玩家发送游戏消息（插件经 {@link GameContext#send} 触发）。
     *
     * @param userId 目标
     * @param cmd    协议 cmd
     * @param msg    消息
     */
    void send(long userId, String cmd, Object msg);

    /**
     * 向全房广播（插件经 {@link GameContext#broadcast} 触发）。
     *
     * @param cmd 协议 cmd
     * @param msg 消息
     */
    void broadcast(String cmd, Object msg);

    /**
     * 房间状态发生变化，需要按观察者投影下发全量状态（{@code 2_100 RoomStateNotify}）。
     *
     * @param room 房间（只读访问）
     */
    void publishState(Room room);

    /**
     * 本局结算（{@code 2_102 SettlementNotify}），并触发结算端口落库。
     *
     * @param room    房间
     * @param outcome 结算结果
     */
    void publishSettlement(Room room, SettlementOutcome outcome);

    /**
     * 房间已解散（{@code 2_103 RoomDismissedNotify}），runtime 之后回收 actor。
     *
     * @param room   房间
     * @param reason 解散原因
     */
    void publishDismissed(Room room, String reason);

    /**
     * 给单个玩家回错误（{@code 2_200 RoomErrorNotify}），不改变局面。
     *
     * @param userId      目标
     * @param resultConst 错误码
     * @param message     说明
     */
    void publishError(long userId, int resultConst, String message);
}
