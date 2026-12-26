package com.zyd.game.misc.room.core;

/**
 * <b>房间指标出口</b>：核心（纯 Java）只报告事件，具体计量后端由消费模块注入
 * （mainserver 的 Micrometer 实现，见 {@code MicrometerRoomMetrics}）。
 *
 * <h2>为什么是端口而不是直接依赖 Micrometer</h2>
 * {@code room/core} 必须能脱离引擎与计量库单测（设计 §1、§11）；未装配时用
 * {@link #NOOP}，核心行为不受影响。
 *
 * <h2>方法一律是 default 空实现</h2>
 * 新增指标不应迫使每个实现（用例替身、crossserver 的缺省装配）跟着改。
 *
 * <p><b>并发</b>：调用发生在房间 actor 串行上下文或 RoomManager 的建房路径上；
 * 实现必须线程安全（Micrometer 的 Counter / Timer 本身线程安全）。
 */
public interface RoomMetrics {

    /**
     * 不采集任何指标。
     */
    RoomMetrics NOOP = new RoomMetrics() {
    };

    /**
     * 建房成功。
     *
     * @param roomType 房间类型 id
     */
    default void roomCreated(String roomType) {
    }

    /**
     * 房间解散（被回收 / 清空 / 关服）。
     *
     * @param roomType 房间类型 id
     * @param reason   解散原因（{@code empty} / {@code emptyReclaim} / {@code managerClose} / …）
     */
    default void roomDismissed(String roomType, String reason) {
    }

    /**
     * 一局开始（{@code onStart} 成功、进入 {@code PLAYING}）。
     *
     * @param roomType 房间类型 id
     */
    default void gameStarted(String roomType) {
    }

    /**
     * 一局结算（进入 {@code SETTLEMENT}）。
     *
     * @param roomType   房间类型 id
     * @param durationMs 本局时长（毫秒）
     */
    default void gameSettled(String roomType, long durationMs) {
    }

    /**
     * 一条玩家操作被框架拒绝（错误码即 {@code resultConst}）。
     *
     * @param resultConst 错误码
     */
    default void cmdRejected(int resultConst) {
    }

    /**
     * 在线座位超过宽限被转为托管。
     *
     * @param seats 本次转为托管的座位数
     */
    default void trusteeActivated(int seats) {
    }

    /**
     * 陈旧计时器到期被丢弃（代数不匹配）。
     */
    default void timerStaleDropped() {
    }
}
