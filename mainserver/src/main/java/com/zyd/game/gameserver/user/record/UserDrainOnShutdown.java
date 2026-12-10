package com.zyd.game.gameserver.user.record;

import com.zyd.game.gameserver.user.User;
import com.zyd.game.gameserver.user.UserImpl;

import com.zyd.game.gameserver.log.MainLogger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

/**
 * 关服排空：把在线用户的「保存」动作在关闭前跑一遍，并给出可读的结果。
 *
 * <p><b>为什么需要它</b>：正常下线由会话关闭驱动（`handleUserRelate` → 登出事件 → 在线记录 save）。
 * 但关服时在线用户的会话可能还开着，如果直接 `shutdown()`，这些用户当天的在线时长就丢了 ——
 * 现象是「关服前在线的人，第二天看在线记录少了一段」，而日志里没有任何错误。
 *
 * <p><b>为什么顺序执行、且超时只控制「是否开始下一个」</b>：保存是「不可丢」的动作，
 * 用线程池并行 + 中断去抢超时，会把「保存到一半被中断」变成新的数据损坏源；
 * 所以这里串行，`timeoutMs` 的语义是<b>开始下一个保存的预算</b>。
 * 单次保存本身卡住（例如 DB 连接挂死）无法被本类打断 —— 这是已知限制，
 * 兜底靠 DB 侧超时（连接池 `connectionTimeout`），本类只保证「不再开始新的保存」并如实报告剩余人数。
 *
 * <p><b>失败语义</b>：单个用户保存失败不中断其余用户（继续排空），但会累加 `failed` 并记 warn；
 * 结果里带上失败数与未处理数，调用方据此决定「关服是否算干净退出」。
 *
 * <p><b>并发</b>：调用方应在「不再接受新登录、且会话已停止产生新任务」之后调用；
 * 本类不持有锁，也不改用户状态（只读 user 属性并调用保存）。
 */
public final class UserDrainOnShutdown {

    /** 单个用户的保存动作。实现方负责「保存失败要抛」，由本类统一计数与记日志。 */
    public interface UserFlusher {
        void flush(UserImpl user) throws Exception;
    }

    /** 排空结果：调用方据此判断关服是否干净。 */
    public static final class Result {
        final int total;
        final int flushed;
        final int failed;
        final boolean timedOut;
        final List<Long> notFlushedUserIds;

        Result(int total, int flushed, int failed, boolean timedOut, List<Long> notFlushedUserIds) {
            this.total = total;
            this.flushed = flushed;
            this.failed = failed;
            this.timedOut = timedOut;
            this.notFlushedUserIds = Collections.unmodifiableList(new ArrayList<Long>(notFlushedUserIds));
        }

        /** 一行可读摘要，直接进日志/报告。 */
        public String describe() {
            return "关服排空: total=" + total + " flushed=" + flushed + " failed=" + failed
                    + " timedOut=" + timedOut
                    + (notFlushedUserIds.isEmpty() ? "" : " notFlushed=" + notFlushedUserIds);
        }
    }

    private UserDrainOnShutdown() {
    }

    /**
     * 依次对每个在线用户执行 {@code flusher}，直到预算耗尽。
     *
     * @param users     在线用户快照（调用方自己取快照，避免排空期间集合变化）
     * @param flusher   保存动作
     * @param timeoutMs 开始下一个保存的预算；{@code <=0} 表示不限制
     */
    public static Result drain(Collection<UserImpl> users, UserFlusher flusher, long timeoutMs) {
        List<Long> notFlushed = new ArrayList<Long>();
        if (users == null || users.isEmpty()) {
            return new Result(0, 0, 0, false, notFlushed);
        }
        long deadlineNs = timeoutMs > 0 ? System.nanoTime() + timeoutMs * 1_000_000L : Long.MAX_VALUE;
        int flushed = 0;
        int failed = 0;
        boolean timedOut = false;
        int index = 0;
        for (UserImpl user : users) {
            index++;
            if (System.nanoTime() >= deadlineNs) {
                timedOut = true;
                // 当前这个还没开始，连同后面的都算「未处理」
                notFlushed.add(user.getIdKey());
                continue;
            }
            try {
                flusher.flush(user);
                flushed++;
            } catch (Throwable t) {
                failed++;
                MainLogger.defaultLog.warn("<UserDrainOnShutdown> 保存失败，继续排空下一个。user={}", user, t);
            }
        }
        if (timedOut) {
            MainLogger.defaultLog.warn("<UserDrainOnShutdown> 排空超时（预算 {}ms），已处理 {}/{}，剩余未处理 {} 人",
                    timeoutMs, index - notFlushed.size(), users.size(), notFlushed.size());
        }
        return new Result(users.size(), flushed, failed, timedOut, notFlushed);
    }
}
