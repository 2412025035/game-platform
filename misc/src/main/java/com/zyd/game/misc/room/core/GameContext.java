package com.zyd.game.misc.room.core;

import java.util.List;
import java.util.random.RandomGenerator;

/**
 * 插件能对房间做的事（受限能力面，见设计 §3）。
 *
 * <p>插件<b>只能</b>经这里操作房间：推送、计时、阶段迁移、读座位。它拿不到
 * {@link Room} 本身，所以不可能绕过守卫或从别的线程改状态。
 */
public interface GameContext {

    /** 房间号。 */
    String roomId();

    /** 当前局数（从 1 开始）。 */
    int round();

    /** 当前状态版本；每次玩家可见变化后递增。 */
    long stateVersion();

    /** 座位快照（按座位号）。 */
    List<Seat> seats();

    /**
     * 查某玩家的座位。
     *
     * @param userId 玩家
     * @return 座位快照；不在座返回 {@code null}
     */
    Seat seatOf(long userId);

    /**
     * 向一个在线座位推送。
     *
     * @param userId 目标；不在座或离线时静默跳过（重连靠全量同步）
     * @param cmd    协议 cmd
     * @param msg    消息对象
     */
    void send(long userId, String cmd, Object msg);

    /** 向所有在座玩家推送（逐座位调用 {@link #send}，由投影决定各自内容）。 */
    void broadcast(String cmd, Object msg);

    /**
     * 武装一次性计时器；会先取消上一个（代数 +1，陈旧任务会被丢弃）。
     *
     * @param delayMillis 延迟
     * @param kind        超时种类名
     */
    void armTimer(long delayMillis, String kind);

    /** 取消当前计时器（代数 +1）。 */
    void cancelTimer();

    /**
     * 受守卫的阶段迁移。
     *
     * @param expected 期望的当前阶段
     * @param next     目标阶段
     * @return 是否成功
     */
    boolean transition(RoomPhase expected, RoomPhase next);

    /** 结束本局并进入结算（框架随后迁移到 {@code SETTLEMENT} 并调用 {@link GameHandler#settle}）。 */
    void endRound();

    /** 向全体推送一条错误（不改变局面）。 */
    void error(long userId, int resultConst, String message);

    /** 服务端安全随机源；插件不得使用 {@link Math#random()}。 */
    RandomGenerator random();

    /**
     * 当前时刻（epoch 毫秒，来自注入的时钟）。
     *
     * <p>插件算「截止时刻 = 现在 + 超时」时要它；用例里是固定时钟，所以不要自己读
     * {@link System#currentTimeMillis()}（那样测试不可复现）。
     *
     * @return 当前时刻
     */
    long nowMillis();

    /**
     * 本房间的插件私有状态槽（默认 {@code null}）。
     *
     * <p><b>为什么需要</b>：{@link GameHandler} 实例被同类型的所有房间共用，
     * 插件不能把局面存在自己的字段里（那是跨房间串局）。状态必须挂在房间上，
     * 而插件拿不到 {@link Room} 本身，所以由上下文提供一个槽。
     *
     * <p>读写只发生在房间串行上下文里，不需要同步；房间回收前由插件在
     * {@link GameHandler#onDestroy} 里清空。
     *
     * @return 插件上一次存进去的对象
     */
    Object state();

    /**
     * 写插件私有状态。
     *
     * @param state 新状态；{@code null} 表示清空
     */
    void setState(Object state);
}
