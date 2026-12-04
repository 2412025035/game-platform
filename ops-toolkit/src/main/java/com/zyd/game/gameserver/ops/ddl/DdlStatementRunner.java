package com.zyd.game.gameserver.ops.ddl;

import java.util.List;

/**
 * <b>在一个库上按顺序执行一批语句</b>。
 *
 * <p><b>为什么整批交给它、而不是逐条回调</b>：幂等 DDL 里常出现
 * {@code SET @x := ...} → {@code PREPARE} → {@code EXECUTE} → {@code DEALLOCATE}，
 * 这些语句依赖<b>同一条连接的会话状态</b>（用户变量、预处理语句）。逐条开连接会让它们失效，
 * 而失效的方式是「@ddl 是 NULL」这种难以定位的错误。
 *
 * <p><b>失败必须抛</b>，并在消息里带「第几条语句 + 语句开头」—— 报告要能直接定位到脚本里的位置。
 *
 * <p><b>并发</b>：实现必须线程安全（同一实例的多个库可能被并发执行；本工具当前串行）。
 */
@FunctionalInterface
public interface DdlStatementRunner {

    /**
     * 在 {@code database} 上依次执行 {@code statements}。
     *
     * @throws Exception 任一条失败（实现应把「第几条 + 语句摘要」写进异常消息）
     */
    void run(DdlInstance instance, String database, List<String> statements) throws Exception;
}
