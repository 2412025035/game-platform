package com.zyd.game.jdbc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/**
 * {@link DeferredSql} 的语义：<b>一条 SQL + N 行参数 → 一条多行语句，且不认识主键</b>。
 *
 * <p>这些断言守的是「开发者写的东西与真正执行的 SQL 一致」：
 * 行顺序、参数顺序、尾子句位置，以及「联合主键只是占位符多几个」这一点 ——
 * 后者是它能用于所有表（而不只是 {@code user_item}）的前提。
 */
public class DeferredSqlTest {

    @Test
    public void rendersOneStatementWithAllRows() {
        List<Object[]> rows = new ArrayList<>();
        rows.add(new Object[] {7L, "currency", 1, 500L, 1000L});
        rows.add(new Object[] {7L, "currency", 2, -30L, 1000L});

        DeferredSql.Rendered rendered = DeferredSql.render(
                "INSERT INTO user_item(UserId, ItemType, DefineId, Amount, UpdatedAtMs) VALUES ",
                "(?, ?, ?, ?, ?)",
                " ON DUPLICATE KEY UPDATE Amount = Amount + VALUES(Amount)",
                rows);

        assertTrue(rendered.hasRows());
        assertEquals(2, rendered.rows());
        assertEquals("INSERT INTO user_item(UserId, ItemType, DefineId, Amount, UpdatedAtMs) VALUES "
                        + "(?, ?, ?, ?, ?), (?, ?, ?, ?, ?)"
                        + " ON DUPLICATE KEY UPDATE Amount = Amount + VALUES(Amount)",
                rendered.sql());
        assertEquals("参数按行顺序拼接（每行 5 个）", 10, rendered.args().length);
        assertEquals(7L, rendered.args()[0]);
        assertEquals(-30L, rendered.args()[8]);
    }

    @Test
    public void compositePrimaryKeyIsJustMorePlaceholders() {
        // 联合主键 (ZoneId, UserId, Seq)：公共层不需要知道哪几列是主键，只是每行 4 个值。
        List<Object[]> rows = new ArrayList<>();
        rows.add(new Object[] {11, 7L, 1L, "payload-1"});
        rows.add(new Object[] {11, 7L, 2L, "payload-2"});

        DeferredSql.Rendered rendered = DeferredSql.render(
                "INSERT INTO zone_mail(ZoneId, UserId, Seq, Payload) VALUES ",
                "(?, ?, ?, ?)",
                "",
                rows);

        assertEquals(2, rendered.rows());
        assertTrue("尾子句为空时不该多出内容：" + rendered.sql(),
                rendered.sql().endsWith("(?, ?, ?, ?), (?, ?, ?, ?)"));
        assertEquals(8, rendered.args().length);
        assertEquals("payload-2", rendered.args()[7]);
    }

    @Test
    public void emptyRowsProduceNothingToExecute() {
        DeferredSql.Rendered rendered = DeferredSql.render(
                "INSERT INTO t(a) VALUES ", "(?)", "", List.of());

        assertFalse("没有行时不能拼出空 VALUES（那是语法错误），调用方据此跳过执行", rendered.hasRows());
        assertEquals("", rendered.sql());
        assertEquals(0, rendered.rows());
        assertEquals(0, rendered.args().length);
    }

    @Test
    public void nullRowIsRejectedWithItsIndex() {
        List<Object[]> rows = new ArrayList<>();
        rows.add(new Object[] {1});
        rows.add(null);

        try {
            DeferredSql.render("INSERT INTO t(a) VALUES ", "(?)", "", rows);
            fail("null 行必须当场失败（否则会在绑定参数时才炸，报错指不到是哪一行）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("第 2 行"));
        }
    }

    @Test
    public void blankHeadOrRowIsRejected() {
        try {
            DeferredSql.render(" ", "(?)", "", List.<Object[]>of(new Object[] {1}));
            fail("head 就是这条 SQL 的开头，不能空");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("head"));
        }
        try {
            DeferredSql.render("INSERT INTO t(a) VALUES ", "", "", List.<Object[]>of(new Object[] {1}));
            fail("没有占位符就不知道每行写几个值");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("row"));
        }
    }
}
