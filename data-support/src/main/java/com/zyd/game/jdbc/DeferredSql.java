package com.zyd.game.jdbc;

import java.util.ArrayList;
import java.util.List;

/**
 * <b>「写法就是一条 SQL，只是延后执行」</b>：把多行参数渲染成一条多行语句。
 *
 * <h2>为什么需要它</h2>
 * 批量刷库最容易写歪的地方是<b>把「攒」和「写」混在一起</b>：调用方拿到的是领域对象
 * （用户、物品、增量），于是「这到底会发几条 SQL、长什么样」只有读过实现的人知道。
 * 这里的取舍是：<b>调用方写 SQL 的形状</b>（头 + 行占位 + 尾），把每行的参数交给它，
 * 由它渲染成「一条语句、N 行」—— 开发者一眼就知道自己在写什么，只是执行被延后了。
 *
 * <pre>{@code
 * // 与 jdbc.update(sql, args...) 同一种写法，区别只是「N 行一起写」
 * DeferredSql.Rendered one = DeferredSql.render(
 *         "INSERT INTO user_item(UserId, ItemType, DefineId, Amount, UpdatedAtMs) VALUES ",
 *         "(?, ?, ?, ?, ?)",
 *         " ON DUPLICATE KEY UPDATE Amount = Amount + VALUES(Amount)",
 *         rows);
 * jdbc.update(one.sql(), one.args());
 * }</pre>
 *
 * <h2>为什么切块不在这里做</h2>
 * 「一条语句写多少行」直接决定<b>失败时的原子边界</b>：一条多行语句要么全成、要么全不成，
 * 而两条语句之间失败就是「前一条已提交」。切块单位必须与调用方的「可回滚单位」对齐
 * （物品余额按「用户」回滚，所以按组切，不能按行切）。所以这里只渲染<b>一条</b>，
 * 切块由调用方决定，并在注释里说明它为什么这样切。
 *
 * <h2>它不认识任何主键</h2>
 * 每行的参数就是<b>按占位符顺序排列的列值</b> —— 表有联合主键（例如
 * {@code (ZoneId, UserId, ItemType, DefineId)}）时，只是占位符多几个、每行多几个值，
 * 这里<b>不需要知道哪几列是主键</b>。这正是它比「按 userId 分组」更通用的原因：
 * 分片键/主键的语义留在各自的存储实现里（物品是 {@code userId}，别的表可能是
 * {@code zoneId + 业务键}），公共层只负责「一条 SQL + N 行参数」。
 *
 * <p><b>并发</b>：全部静态方法，无状态。
 */
public final class DeferredSql {

    private DeferredSql() {
    }

    /**
     * 把多行参数渲染成一条多行语句。
     *
     * @param head 语句头（到 {@code VALUES} 为止），例如 {@code "INSERT INTO t(a, b) VALUES "}
     * @param row  单行的占位符，例如 {@code "(?, ?)"}
     * @param tail 语句尾（例如 {@code ON DUPLICATE KEY UPDATE ...}）；可为空串
     * @param rows 每行的参数（顺序与占位符一致）
     * @return 渲染结果；{@code rows} 为空时 {@link Rendered#rows()} 为 0、{@code sql()} 为空串
     */
    public static Rendered render(String head, String row, String tail, List<Object[]> rows) {
        if (head == null || head.isBlank()) {
            throw new IllegalArgumentException("head 不能为空：它就是这条 SQL 的开头");
        }
        if (row == null || row.isBlank()) {
            throw new IllegalArgumentException("row 不能为空：没有占位符就不知道每行写几个值");
        }
        if (rows == null || rows.isEmpty()) {
            // 没有行就<b>不要</b>拼一个空 VALUES 出来（那是语法错误），由调用方据此跳过执行。
            return new Rendered("", new Object[0], 0);
        }
        StringBuilder sql = new StringBuilder(head.length() + rows.size() * row.length() + 32);
        sql.append(head);
        List<Object> args = new ArrayList<>(rows.size() * 8);
        int index = 0;
        for (Object[] rowArgs : rows) {
            if (rowArgs == null) {
                throw new IllegalArgumentException("第 " + (index + 1) + " 行的参数是 null");
            }
            if (index > 0) {
                sql.append(", ");
            }
            sql.append(row);
            for (Object arg : rowArgs) {
                args.add(arg);
            }
            index++;
        }
        sql.append(tail == null ? "" : tail);
        return new Rendered(sql.toString(), args.toArray(), rows.size());
    }

    /**
     * 渲染结果：一条可执行的语句。
     *
     * @param sql  语句文本（{@code rows() == 0} 时为空串）
     * @param args 按位置绑定的参数（顺序 = 各行参数的拼接顺序）
     * @param rows 这条语句包含几行（0 = 没有要写的行，调用方应跳过执行）
     */
    public record Rendered(String sql, Object[] args, int rows) {

        public Rendered {
            if (sql == null) {
                throw new IllegalArgumentException("sql 不能为 null（没有行时用空串）");
            }
            args = args == null ? new Object[0] : args;
        }

        /** 是否有内容需要执行。 */
        public boolean hasRows() {
            return rows > 0;
        }
    }
}
