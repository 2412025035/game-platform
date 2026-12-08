package com.zyd.game.actor.pool.internal;

import java.util.concurrent.RejectedExecutionException;

/**
 * 「邮箱满」这一种拒绝。<b>只用于让重试逻辑认出该重试哪种拒绝</b>，业务侧不需要感知它。
 * <p>
 * 为什么要有这个子类型：{@link RejectedExecutionException} 在本模块同时表示三件事 ——
 * 邮箱满（背压，值得让一下再试）、runtime 已关闭（再试也没用）、邮箱持续被回收（换新邮箱也失败，
 * 属于内部重试已耗尽的终态）。{@code ActorSubmitRetry} 只该对第一种重试；靠
 * {@code e.getMessage()} 判断既脆又会随文案改动静默失效，所以把分类交给类型。
 * <p>
 * <b>兼容性</b>：它是子类型，所以所有既有的 {@code catch (RejectedExecutionException e)} 与
 * {@code assertThrows(RejectedExecutionException.class)} 都照常工作；本类型不导出
 * （{@code module-info} 只导出 {@code com.zyd.game.actor}）。
 * <p>
 * <b>并发约定</b>：异常对象由拒绝时的线程构造并立即抛出/兑现到 future，不跨线程共享。
 */
public final class MailboxFullException extends RejectedExecutionException {

    private static final long serialVersionUID = 1L;

    public MailboxFullException(String message) {
        super(message);
    }
}
