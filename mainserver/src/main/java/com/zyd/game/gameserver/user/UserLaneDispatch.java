package com.zyd.game.gameserver.user;

import com.zyd.game.engine.api.SessionRequestExecutor;
import com.zyd.game.gameserver.constant.ResultConst;
import com.zyd.game.gameserver.log.MainLogger;

/**
 * <b>把任务投到「某个用户所在会话」的 lane 上</b>（唯一的回落通道；userjob 那条已于 2026-11-16 删除）。
 *
 * <p><b>为什么需要这一层</b>（2026-11-09）：{@code UserService.runIfOnline*} 原来无条件调
 * {@code MyRequestExecutor.sendJob2UserLocally}，而它直接用 {@code userJobManagementService} ——
 * 没有 userjob 客户端时该字段为 {@code null}，于是 <b>NPE</b>。
 * 触发条件是「{@code ZoneOpenDayScheduler} 检测到开服天数变化 + 此刻有在线玩家」，
 * 表现是每 3 秒一条调度异常、客户端收不到 {@code ZoneOpenDaysChangeEvent}（从外部看只是「开服天数没更新」）。
 * 现在这一段是<b>唯一</b>的会话投递实现。
 *
 * <p><b>为什么不能简单降级成「当前线程直跑」</b>：那条路的语义是「同一会话严格 FIFO」。
 * 直跑会让这个任务插到正在执行的消息处理中间，而它改的正是同一个 {@code User} 的状态 ——
 * 这是把「偶发数据错乱」换掉「一条调度异常」，更糟。
 *
 * <p><b>投递被拒怎么办</b>：{@code submit} 在「邮箱满 / runtime 已关闭」时抛
 * {@code RejectedExecutionException}。这里<b>不重试、不直跑</b>，只记一条 WARN 并返回
 * {@link ResultConst#EXCEPTION} —— 调用方（{@code runIfOnline}）会走「用户不在线」那条分支，
 * 这是它能做的最合理动作；重试会把一次满邮箱变成一条堵死的调度线程。
 *
 * <p><b>并发</b>：无状态；{@link SessionRequestExecutor} 本身线程安全（可从任意线程提交）。
 */
final class UserLaneDispatch {

    private UserLaneDispatch() {
    }

    /**
     * 投递到 {@code sessionIdKey} 的 lane（只入队，不等待执行）。
     *
     * @param lane         引擎的会话串行执行器（不能为 {@code null}；为 null 说明组合根装配错了）
     * @param sessionIdKey 目标会话（{@code User#getSessionIdKey()}）
     * @param userId       仅用于日志定位（投递失败时要知道是谁的任务没投出去）
     * @param job          任务体
     * @return {@link ResultConst#SUCCESS} = 已入队；{@link ResultConst#EXCEPTION} = 被拒（已记 WARN）
     */
    static ResultConst post(SessionRequestExecutor lane, int sessionIdKey, Long userId, Runnable job) {
        try {
            lane.submit(sessionIdKey, job);
            return ResultConst.SUCCESS;
        } catch (RuntimeException e) {
            // 邮箱满 / runtime 已关闭：这条任务没投出去。不重试（会把一次满邮箱变成堵死的调度线程），
            // 也不直跑（会破坏同会话 FIFO）。
            MainLogger.defaultLog.warn("<UserLaneDispatch> 投递到会话 lane 被拒（邮箱满或 runtime 已关闭），"
                    + "按「没投出去」返回：userId={} sessionIdKey={} 原因={}", userId, sessionIdKey, e.toString());
            return ResultConst.EXCEPTION;
        }
    }
}
