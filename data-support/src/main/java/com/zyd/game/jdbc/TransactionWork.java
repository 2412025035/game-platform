package com.zyd.game.jdbc;

/**
 * 事务回调：拿到事务内的 {@link Tx} 执行操作并返回结果。
 *
 * <p><b>不要在里面做重活</b>（网络调用、等锁、读大文件）：事务持有的行锁会一直挂着，
 * 并发一上来就变成互相等待。跨进程调用应该在事务外做完，再进来写。
 *
 * @param <T> 事务结果
 */
@FunctionalInterface
public interface TransactionWork<T> {

    T apply(Tx tx);
}
