package com.zyd.game.gameserver.ops.ddl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;

import org.junit.Test;

/**
 * {@link SqlStatementSplitter} 的切分口径。
 *
 * <h2>为什么不能只按 {@code ;} 切</h2>
 * 字符串字面量里出现分号（{@code DEFAULT ';'}）会把一条语句切成两条，第二条从字符串中间开始 ——
 * 报错信息会指向脚本的「一半」，比直接失败更难查。注释里的分号同理。
 *
 * <h2>敏感性（1:1）</h2>
 * 去掉单引号状态（直接按 {@code ;} 切）→ {@link #semicolonInsideStringIsNotASeparator()} 红；
 * 去掉可执行注释检查 → {@link #mysqlExecutableCommentIsRejectedInsteadOfDropped()} 红。
 */
public class SqlStatementSplitterTest {

    @Test
    public void simpleStatementsAreSplit() {
        List<String> statements = SqlStatementSplitter.split("SELECT 1; SELECT 2;\n");

        assertEquals(List.of("SELECT 1", "SELECT 2"), statements);
    }

    @Test
    public void semicolonInsideStringIsNotASeparator() {
        List<String> statements = SqlStatementSplitter.split(
                "INSERT INTO t (v) VALUES ('a;b');SELECT ';' AS c");

        assertEquals(2, statements.size());
        assertTrue(statements.get(0).contains("'a;b'"));
        assertEquals("SELECT ';' AS c", statements.get(1));
    }

    @Test
    public void escapedAndDoubledQuotesKeepTheStringIntact() {
        List<String> statements = SqlStatementSplitter.split(
                "SELECT 'it\\'s;ok';SELECT 'it''s;ok'");

        assertEquals(2, statements.size());
        assertTrue(statements.get(0).endsWith("'it\\'s;ok'"));
        assertTrue(statements.get(1).endsWith("'it''s;ok'"));
    }

    @Test
    public void backtickAndDoubleQuoteAreQuotesToo() {
        List<String> statements = SqlStatementSplitter.split(
                "SELECT `a;b` FROM t;SELECT \"x;y\" FROM t");

        assertEquals(2, statements.size());
        assertTrue(statements.get(0).contains("`a;b`"));
        assertTrue(statements.get(1).contains("\"x;y\""));
    }

    @Test
    public void commentsAreDropped() {
        String sql = "-- 头注释；有分号\n"
                + "SELECT 1; # 行尾注释;还有分号\n"
                + "/* 块注释; 也不要 */\n"
                + "SELECT 2";

        assertEquals(List.of("SELECT 1", "SELECT 2"), SqlStatementSplitter.split(sql));
    }

    @Test
    public void doubleDashWithoutWhitespaceIsNotAComment() {
        // MySQL 要求 `--` 后跟空白才是注释；`1--2` 是 1 - (-2)
        List<String> statements = SqlStatementSplitter.split("SELECT 1--2;");

        assertEquals(1, statements.size());
        assertTrue(statements.get(0).contains("1--2"));
    }

    @Test
    public void idempotentDdlBlockSplitsIntoExecutablePieces() {
        String sql = "SET @has := (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE 1=0);\n"
                + "SET @ddl := IF(@has = 0, 'ALTER TABLE `t` ADD COLUMN `c` INT', 'DO 0');\n"
                + "PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;\n";

        List<String> statements = SqlStatementSplitter.split(sql);

        assertEquals("SET / SET / PREPARE / EXECUTE / DEALLOCATE 各自一条（会话变量依赖同一条连接）",
                5, statements.size());
        assertEquals("PREPARE stmt FROM @ddl", statements.get(2));
        assertEquals("EXECUTE stmt", statements.get(3));
        assertEquals("DEALLOCATE PREPARE stmt", statements.get(4));
    }

    @Test
    public void mysqlExecutableCommentIsRejectedInsteadOfDropped() {
        try {
            SqlStatementSplitter.split("/*!40101 SET NAMES utf8 */;\nSELECT 1;");
            fail("可执行注释在服务端会真的执行；当注释丢掉等于静默少执行一条语句");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("/*!"));
        }
    }

    @Test
    public void blankInputYieldsNoStatements() {
        assertTrue(SqlStatementSplitter.split(null).isEmpty());
        assertTrue(SqlStatementSplitter.split("   \n\t").isEmpty());
        assertTrue("只有注释也算空", SqlStatementSplitter.split("-- x\n/* y */\n").isEmpty());
        assertTrue(SqlStatementSplitter.split(";;;").isEmpty());
    }
}
