package com.zyd.game.sql.console;

import java.util.List;

/**
 * <b>一条语句的执行结果</b>：查询给出列与行，更新给出影响行数，失败给出错误。
 *
 * <p>同一个 {@code index} 下可能出现多条：JDBC 的一条语句可以返回多个结果集 /
 * 更新计数（{@code getMoreResults()}），控制台把它们并列显示，{@code sql} 相同。
 *
 * <h2>字段口径</h2>
 * <ul>
 *   <li>{@code columns == null} 表示这条不是查询；此时 {@code rows} 也为 {@code null}；</li>
 *   <li>{@code updateCount == -1} 表示不是更新语句（查询或失败）；</li>
 *   <li>{@code truncated} 为 {@code true} 表示结果行数超过本次上限，{@code rows} 只有前
 *       {@code maxRows} 行 —— 页面与 CSV 导出拿到的都是这份截断后的结果，不会偷偷补查；</li>
 *   <li>{@code error != null} 表示这条语句失败；失败后同批剩余语句不再执行（见
 *       {@link ExecutionReport#failedIndex()}）。</li>
 * </ul>
 *
 * <p><b>并发</b>：不可变值对象。
 */
public record StatementResult(
        int index,
        String sql,
        long elapsedMs,
        List<String> columns,
        List<List<String>> rows,
        int updateCount,
        boolean truncated,
        String error) {

    /** 是否为查询结果（有列）。 */
    public boolean isQuery() {
        return columns != null;
    }
}
