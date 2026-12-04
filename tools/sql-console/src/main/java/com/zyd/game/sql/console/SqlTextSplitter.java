package com.zyd.game.sql.console;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * <b>把一段 SQL 文本切成单条语句</b>：按 {@code ;} 切，但<b>不切</b>引号里、注释里的分号。
 *
 * <h2>为什么不直接把整段交给 {@code Statement.execute}</h2>
 * 多语句执行依赖驱动的 {@code allowMultiQueries} 开关（MySQL Connector/J 默认关闭），
 * 而本工具不绑定驱动（默认 MariaDB 驱动，允许换成 MySQL 原生驱动）。自己切分后逐条执行，
 * 行为与驱动无关，也能在失败时精确报出「第几条语句」。
 *
 * <h2>与 ops-toolkit 的 SqlStatementSplitter 是什么关系</h2>
 * 规则相同（有意重复一份）：{@code tools/} 里的工具不得依赖服务端模块 ——
 * 为了一段切分逻辑把 mainserver / engine 整条依赖链拉进「执行一条 SQL」的工具里不划算。
 * 两份都要改时，以本类的 javadoc 与用例为准，并同步另一边。
 *
 * <h2>切分规则（够用即可，不做完整 SQL 解析器）</h2>
 * <ul>
 *   <li>单引号 / 双引号 / 反引号内的 {@code ;} 不切；反斜杠转义与 {@code ''} 双写都按字面处理；</li>
 *   <li>{@code -- }（后跟空白）与 {@code #} 是行注释，{@code /* ... *}{@code /} 是块注释；注释被丢弃；</li>
 *   <li><b>MySQL 可执行注释（{@code /*! ... *}{@code /}）直接报错</b>：它在服务端会真的执行，
 *       当注释丢掉等于<b>静默少执行一条语句</b>；</li>
 *   <li>空语句（只有空白/注释）被跳过。</li>
 * </ul>
 *
 * <p><b>刻意不做的事</b>：不处理 {@code DELIMITER}（那是 mysql 客户端的命令，不是 SQL）。
 * 控制台里不要建存储过程；需要时用别的客户端。
 *
 * <p><b>并发</b>：纯静态方法，无状态。
 */
public final class SqlTextSplitter {

    private SqlTextSplitter() {
    }

    /**
     * 切分。
     *
     * @param sql 文本；{@code null} / 空白返回空列表
     * @return 单条语句（已 trim、已去掉行尾分号）
     * @throws IllegalArgumentException 含 MySQL 可执行注释
     */
    public static List<String> split(String sql) {
        if (sql == null || sql.isBlank()) {
            return Collections.emptyList();
        }
        List<String> statements = new ArrayList<String>();
        StringBuilder current = new StringBuilder();
        int index = 0;
        int length = sql.length();
        char quote = 0;
        while (index < length) {
            char ch = sql.charAt(index);
            if (quote != 0) {
                current.append(ch);
                if (ch == '\\' && index + 1 < length) {
                    current.append(sql.charAt(index + 1));
                    index += 2;
                    continue;
                }
                if (ch == quote) {
                    if (index + 1 < length && sql.charAt(index + 1) == quote) {
                        current.append(quote);
                        index += 2;
                        continue;
                    }
                    quote = 0;
                }
                index++;
                continue;
            }
            if (ch == '\'' || ch == '"' || ch == '`') {
                quote = ch;
                current.append(ch);
                index++;
                continue;
            }
            if (ch == '-' && index + 1 < length && sql.charAt(index + 1) == '-'
                    && (index + 2 >= length || Character.isWhitespace(sql.charAt(index + 2)))) {
                index += 2;
                while (index < length && sql.charAt(index) != '\n') {
                    index++;
                }
                current.append('\n');
                continue;
            }
            if (ch == '#') {
                while (index < length && sql.charAt(index) != '\n') {
                    index++;
                }
                current.append('\n');
                continue;
            }
            if (ch == '/' && index + 1 < length && sql.charAt(index + 1) == '*') {
                if (index + 2 < length && sql.charAt(index + 2) == '!') {
                    // 可执行注释在服务端会真的执行。当注释丢掉等于静默少执行一条语句，
                    // 而页面会显示「成功」—— 那比直接报错危险得多。
                    throw new IllegalArgumentException("不支持 MySQL 可执行注释（/*! ... */）："
                            + "请先展开它再执行。位置≈" + index);
                }
                index += 2;
                while (index + 1 < length && !(sql.charAt(index) == '*' && sql.charAt(index + 1) == '/')) {
                    index++;
                }
                index = Math.min(length, index + 2);
                current.append(' ');
                continue;
            }
            if (ch == ';') {
                addIfNotBlank(statements, current);
                current.setLength(0);
                index++;
                continue;
            }
            current.append(ch);
            index++;
        }
        addIfNotBlank(statements, current);
        return Collections.unmodifiableList(statements);
    }

    private static void addIfNotBlank(List<String> statements, StringBuilder current) {
        String statement = current.toString().trim();
        if (!statement.isEmpty()) {
            statements.add(statement);
        }
    }
}
