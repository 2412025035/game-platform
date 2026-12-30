package com.zyd.game.jdbc;

import java.util.function.Function;

/**
 * <b>可复用的事务执行入口</b>：与 {@link Jdbc#inTransaction(TransactionWork)} 同语义
 * （成功提交、抛异常回滚），但把事务内句柄暴露为 {@link SqlExecutor}。
 *
 * <p>为什么单独定义：控制面仓储需要把「租约条件更新 + 路由快照写」放进同一事务，
 * 同时仓储的读/写方法只依赖 {@link SqlExecutor}。{@link Tx} 已实现 {@link SqlExecutor}，
 * 所以同一个仓储可以在事务内复用自己的 SQL 方法；用例也能用内存实现验证「路由写失败
 * 整事务回滚」。
 */
public interface SqlTransactionRunner extends SqlExecutor {

    /** 在一个事务里执行 {@code work}：成功提交、抛异常回滚。 */
    <T> T inTransaction(Function<SqlExecutor, T> work);
}
