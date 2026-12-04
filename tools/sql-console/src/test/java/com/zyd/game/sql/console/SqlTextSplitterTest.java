package com.zyd.game.sql.console;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** {@link SqlTextSplitter} 的切分规则。 */
public class SqlTextSplitterTest {

    @Test
    public void splitsStatements() {
        List<String> statements = SqlTextSplitter.split("select 1; select 2;\n");
        assertEquals(2, statements.size());
        assertEquals("select 1", statements.get(0));
        assertEquals("select 2", statements.get(1));
    }

    @Test
    public void semicolonInsideStringIsNotSplit() {
        List<String> statements = SqlTextSplitter.split("insert into t values ('a;b'); select 2");
        assertEquals(2, statements.size());
        assertTrue(statements.get(0).contains("'a;b'"));
    }

    @Test
    public void doubledQuoteInsideStringIsNotSplit() {
        List<String> statements = SqlTextSplitter.split("select 'it''s; ok'; select 2");
        assertEquals(2, statements.size());
        assertTrue(statements.get(0).contains("it''s; ok"));
    }

    @Test
    public void backtickIdentifierKeepsSemicolon() {
        List<String> statements = SqlTextSplitter.split("select `we;ird` from t; select 2");
        assertEquals(2, statements.size());
        assertTrue(statements.get(0).contains("`we;ird`"));
    }

    @Test
    public void lineCommentsAreDropped() {
        List<String> statements = SqlTextSplitter.split("-- 注释; 不切\nselect 1 # 行尾; 也不切\n; select 2");
        assertEquals(2, statements.size());
        assertEquals("select 1", statements.get(0).replaceAll("\\s+", " ").trim());
    }

    @Test
    public void blockCommentsAreDropped() {
        List<String> statements = SqlTextSplitter.split("select /* 注释; 不切 */ 1; select 2");
        assertEquals(2, statements.size());
        assertTrue(statements.get(0).contains("select"));
        assertTrue(!statements.get(0).contains("不切"));
    }

    @Test
    public void blankInputGivesEmptyList() {
        assertTrue(SqlTextSplitter.split(null).isEmpty());
        assertTrue(SqlTextSplitter.split("   \n\t ").isEmpty());
        assertTrue(SqlTextSplitter.split("-- 只有注释\n").isEmpty());
    }

    @Test
    public void mysqlExecutableCommentIsRejected() {
        try {
            SqlTextSplitter.split("select /*!40101 1 */");
            fail("应当拒绝 MySQL 可执行注释");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("可执行注释"));
        }
    }
}
