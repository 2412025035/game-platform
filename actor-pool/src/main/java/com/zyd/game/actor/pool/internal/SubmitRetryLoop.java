package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorLog;
import com.zyd.game.actor.pool.ActorSubmitRetry;

import java.util.concurrent.locks.LockSupport;

/**
 * 有界重试的唯一实现：被拒 → 退避 → 再试，最多 {@link ActorSubmitRetry#maxRetries()} 次。
 * <p>
 * <b>为什么单独一个类</b>：它的判据（重试几次、等多久、遇中断怎么办）必须能被用例直接钉住。
 * 若把它写在 {@code ActorManager} 里，用例就只能经「真实 runtime + 真满队列」才能验证，
 * 而那种用例既慢又依赖调度时序 —— 于是"重试次数对不对"这件事反而没人验。
 * <p>
 * <b>只重试这一种拒绝</b>：{@link MailboxFullException}。runtime 已关闭、邮箱持续被回收
 * 这两类再等也不会变，直接向上抛。
 * <p>
 * <b>并发约定</b>：无状态、不可实例化；{@code run} 在<b>调用方线程</b>上阻塞（{@code parkNanos}），
 * 因此同一时刻本类不持有任何跨线程状态。
 */
final class SubmitRetryLoop {

    private SubmitRetryLoop() {
    }

    /**
     * 执行一次提交，邮箱满时按策略重试。
     *
     * @param retry   重试策略；调用方保证 {@link ActorSubmitRetry#enabled()} 为 {@code true}
     * @param attempt 单次提交动作；抛 {@link MailboxFullException} 表示这一轮被拒
     * @throws MailboxFullException 重试耗尽（抛的是最后一次那个异常实例，消息与不重试时一致）
     */
    static void run(ActorSubmitRetry retry, Runnable attempt) {
        int retried = 0;
        while (true) {
            try {
                attempt.run();
                if (retried > 0) {
                    // 不是故障：背压是持续状态，满队列另有 WARN 限流。这里只为解释"延迟为什么多出几毫秒"。
                    ActorLog.defaultLog.debug(
                            "<ActorManager> submit recovered after {} retries, retry={}", retried, retry);
                }
                return;
            } catch (MailboxFullException full) {
                if (retried >= retry.maxRetries()) {
                    throw full;
                }
                retried++;
                long nanos = retry.backoffNanosForAttempt(retried);
                if (nanos > 0L) {
                    LockSupport.parkNanos(nanos);
                }
                if (Thread.currentThread().isInterrupted()) {
                    // parkNanos 在中断时立刻返回：不再"再试一次"，否则等于把中断变成重试次数。
                    throw full;
                }
            }
        }
    }
}
