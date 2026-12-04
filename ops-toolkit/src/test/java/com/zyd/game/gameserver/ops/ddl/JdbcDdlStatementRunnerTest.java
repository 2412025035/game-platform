package com.zyd.game.gameserver.ops.ddl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import org.junit.Test;

/**
 * {@link JdbcDdlStatementRunner} 的 {@code USE} 改道拦截。
 *
 * <h2>为什么这条要单独测</h2>
 * 「把 item 脚本给 {@code --scope=config}」不会报错：脚本里的 {@code USE `platform_item`}
 * 会把后续语句悄悄改到另一个库。报告写 config、实际改 item，而两边都能连、都能执行。
 * 这条用例把「必须拒绝」钉成断言。
 *
 * <h2>敏感性（1:1）</h2>
 * 去掉 {@code run(...)} 里的 {@code useTarget} 判断 → {@link #mismatchedUseIsRejectedBeforeExecution()} 红
 * （假 {@code Statement} 会抛 UnsupportedOperationException，而不是预期的 SQLException）。
 */
public class JdbcDdlStatementRunnerTest {

    @Test
    public void useTargetParsesOnlyAStandaloneUseStatement() {
        assertEquals("platform_item", JdbcDdlStatementRunner.useTarget("USE platform_item"));
        assertEquals("platform_config", JdbcDdlStatementRunner.useTarget("  use `platform_config`;  "));
        assertEquals("db_x", JdbcDdlStatementRunner.useTarget("USE \"db_x\""));
        assertNull("普通语句不是 USE", JdbcDdlStatementRunner.useTarget("SELECT * FROM t"));
        assertNull("子串里的 USE 不算", JdbcDdlStatementRunner.useTarget("UPDATE t SET x = 'USE y'"));
        assertNull("前缀相近的标识符不算", JdbcDdlStatementRunner.useTarget("USER()"));
        assertNull(JdbcDdlStatementRunner.useTarget(null));
    }

    @Test
    public void mismatchedUseIsRejectedBeforeExecution() throws Exception {
        JdbcDdlStatementRunner runner = new JdbcDdlStatementRunner(instance -> connection());

        try {
            runner.run(new DdlInstance("jdbc:mysql://db1:3306/", "ddl", "pwd"),
                    "platform_config", List.of("USE `platform_item`"));
            fail("USE 改道到别的库必须失败（否则报告写 config、实际改 item）");
        } catch (SQLException expected) {
            assertTrue(expected.getMessage().contains("platform_config"));
            assertTrue(expected.getMessage().contains("platform_item"));
        }
    }

    /**
     * 任何 {@code USE} 都拒绝 —— 包括「与本次目标库相同」的那条。
     *
     * <p>同库的 {@code USE} 看起来无害，但它让「库由谁决定」出现两处答案：
     * 脚本写一次、{@code --scope} 说一次，两者漂移时没有任何地方会报错。
     */
    @Test
    public void anyUseIsRejected() throws Exception {
        JdbcDdlStatementRunner runner = new JdbcDdlStatementRunner(instance -> connection());

        try {
            runner.run(new DdlInstance("jdbc:mysql://db1:3306/", "ddl", "pwd"),
                    "platform_config", List.of("USE `platform_config`"));
            fail("脚本里出现 USE 必须失败（目标库只由 --scope / 文件名 target 决定）");
        } catch (SQLException expected) {
            assertTrue(expected.getMessage().contains("USE"));
            assertTrue(expected.getMessage().contains("platform_config"));
        }
    }

    /** 只实现 run() 会走到的三个方法：setCatalog / createStatement / close。 */
    private static Connection connection() {
        return (Connection) Proxy.newProxyInstance(
                JdbcDdlStatementRunnerTest.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "setCatalog":
                        case "close":
                            return null;
                        case "createStatement":
                            return statement();
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                });
    }

    private static java.sql.Statement statement() {
        return (java.sql.Statement) Proxy.newProxyInstance(
                JdbcDdlStatementRunnerTest.class.getClassLoader(),
                new Class<?>[]{java.sql.Statement.class},
                (proxy, method, args) -> {
                    if ("close".equals(method.getName())) {
                        return null;
                    }
                    if ("execute".equals(method.getName())) {
                        return Boolean.TRUE;
                    }
                    throw new UnsupportedOperationException("不应执行到语句：" + method.getName());
                });
    }
}
