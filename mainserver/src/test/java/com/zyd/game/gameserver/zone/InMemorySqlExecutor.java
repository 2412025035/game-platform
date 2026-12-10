package com.zyd.game.gameserver.zone;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.zyd.game.jdbc.RowMapper;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>测试用的内存库</b>：实现合服迁移器用到的那一小撮 SQL，用来模拟「两个彼此不可见的物理实例」。
 *
 * <h2>为什么要自己写一个</h2>
 * 本仓库没有可用的嵌入式数据库（{@code H2} 既不在依赖里、许可证也不在允许清单内），
 * 而真实 MySQL 夹具在没装库的机器上会被跳过 —— 那样合服用例就等于没跑。
 * 所以这里实现<b>只够用</b>的语法子集，并把它当成「另一个实例」来用：
 * 每次 {@code new} 一个就是一套独立的表空间，源与目标之间没有任何共享状态。
 *
 * <h2>支持的语法（恰好是迁移器会生成的那些）</h2>
 * <ul>
 *   <li>{@code SELECT <cols|*> FROM t [WHERE c = ? [AND ...]] [ORDER BY c] [LIMIT ?] [OFFSET ?]}</li>
 *   <li>{@code INSERT INTO t (c1, c2) VALUES (?, ?)}</li>
 *   <li>{@code UPDATE t SET c = ? WHERE c2 = ? [AND ...]}</li>
 *   <li>{@code DELETE FROM t [WHERE c = ? [AND ...]]}</li>
 * </ul>
 * 其它语句一律抛 {@link IllegalStateException} 并带上原 SQL —— 不支持就报错，不猜。
 *
 * <h2>跨库 SQL 的守卫</h2>
 * 带库名前缀（{@code db.table}）的语句直接抛：合服器严禁拼跨库 SQL，
 * 而这条在「两个实例恰好在同一台机器」的开发环境里是能跑通的，只有在这里拦下来才可靠。
 *
 * <p><b>并发</b>：不是线程安全的（用例里单线程驱动）。需要并发时每个线程用各自的实例。
 */
public final class InMemorySqlExecutor implements SqlExecutor {

    private static final Pattern SELECT = Pattern.compile(
            "(?is)^select\\s+(.+?)\\s+from\\s+([A-Za-z0-9_]+)"
                    + "(?:\\s+where\\s+(.+?))?"
                    + "(?:\\s+order\\s+by\\s+([A-Za-z0-9_]+))?"
                    + "(?:\\s+limit\\s+\\?)?"
                    + "(?:\\s+offset\\s+\\?)?\\s*$");

    private static final Pattern UPDATE = Pattern.compile(
            "(?is)^update\\s+([A-Za-z0-9_]+)\\s+set\\s+(.+?)\\s+where\\s+(.+?)\\s*$");

    private static final Pattern DELETE = Pattern.compile(
            "(?is)^delete\\s+from\\s+([A-Za-z0-9_]+)(?:\\s+where\\s+(.+?))?\\s*$");

    private static final Pattern INSERT = Pattern.compile(
            "(?is)^insert\\s+into\\s+([A-Za-z0-9_]+)\\s*\\((.+?)\\)\\s*values\\s*\\((.+?)\\)\\s*$");

    private static final Pattern CONDITION = Pattern.compile("(?i)^([A-Za-z0-9_]+)\\s*=\\s*\\?$");

    private static final Pattern CROSS_DB = Pattern.compile(
            "(?is)\\b(from|into|update|join)\\s+[A-Za-z0-9_`]+\\s*\\.");

    private final String instanceName;

    private final Map<String, Table> tables = new LinkedHashMap<String, Table>();

    private final List<String> executedSql = new ArrayList<String>();

    /** @param instanceName 实例名（只用于报错信息，便于分辨「源库」还是「目标库」） */
    public InMemorySqlExecutor(String instanceName) {
        this.instanceName = instanceName;
    }

    /** 建表（测试夹具用）。 */
    public InMemorySqlExecutor createTable(String table, String... columns) {
        if (tables.containsKey(table)) {
            throw new IllegalStateException("<" + instanceName + "> 表已存在：" + table);
        }
        tables.put(table, new Table(Arrays.asList(columns)));
        return this;
    }

    /** 直接插一行（测试夹具用）。 */
    public InMemorySqlExecutor insert(String table, Object... values) {
        Table target = requireTable(table);
        if (values.length != target.columns.size()) {
            throw new IllegalArgumentException("<" + instanceName + "> 列数不符：table=" + table
                    + " columns=" + target.columns + " values=" + Arrays.toString(values));
        }
        target.rows.add(values.clone());
        return this;
    }

    public List<Object[]> rows(String table) {
        return Collections.unmodifiableList(requireTable(table).rows);
    }

    public List<String> columns(String table) {
        return Collections.unmodifiableList(requireTable(table).columns);
    }

    public int count(String table) {
        return requireTable(table).rows.size();
    }

    /** 查一行（按某列等值），没有返回 {@code null}。 */
    public Object[] rowWhere(String table, String column, Object value) {
        Table target = requireTable(table);
        int index = columnIndex(target, column);
        for (Object[] row : target.rows) {
            if (equalsValue(row[index], value)) {
                return row;
            }
        }
        return null;
    }

    public String instanceName() {
        return instanceName;
    }

    public List<String> executedSql() {
        return Collections.unmodifiableList(executedSql);
    }

    @Override
    public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
        String statement = normalize(sql);
        executedSql.add(statement);
        guardCrossDatabase(statement);
        Matcher matcher = SELECT.matcher(statement);
        if (!matcher.matches()) {
            throw unsupported(statement);
        }
        Table table = requireTable(matcher.group(2));
        List<String> selected = "*".equals(matcher.group(1).trim())
                ? new ArrayList<String>(table.columns)
                : splitColumns(matcher.group(1));
        int[] selectedIndexes = new int[selected.size()];
        for (int i = 0; i < selected.size(); i++) {
            selectedIndexes[i] = columnIndex(table, selected.get(i));
        }

        List<Condition> conditions = parseConditions(table, matcher.group(3));
        List<Object[]> matched = new ArrayList<Object[]>();
        for (Object[] row : table.rows) {
            // 每行都从第一个参数开始：WHERE 的占位符对每一行都是同一组值
            if (matches(row, conditions, args, new int[]{0})) {
                matched.add(row);
            }
        }

        if (matcher.group(4) != null) {
            int orderIndex = columnIndex(table, matcher.group(4));
            matched.sort((left, right) -> compareValues(left[orderIndex], right[orderIndex]));
        }
        String lowerStatement = statement.toLowerCase(Locale.ROOT);
        int offset = 0;
        int limit = Integer.MAX_VALUE;
        int nextArg = conditions.size();
        if (lowerStatement.contains("limit ?")) {
            limit = ((Number) args[nextArg++]).intValue();
        }
        if (lowerStatement.contains("offset ?")) {
            offset = ((Number) args[nextArg]).intValue();
        }
        List<T> result = new ArrayList<T>();
        for (int i = offset; i < matched.size() && result.size() < limit; i++) {
            Object[] full = matched.get(i);
            // 投影成 SELECT 的列序：RowMapper 按「结果集第几列」取值，不是按表里的列序
            Object[] projected = new Object[selectedIndexes.length];
            for (int c = 0; c < projected.length; c++) {
                projected[c] = full[selectedIndexes[c]];
            }
            result.add(mapRow(selected, projected, mapper));
        }
        return result;
    }

    @Override
    public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... args) {
        List<T> rows = query(sql, mapper, args);
        return rows.isEmpty() ? Optional.<T>empty() : Optional.of(rows.get(0));
    }

    @Override
    public OptionalLong queryLong(String sql, Object... args) {
        List<Long> values = query(sql, rs -> Long.valueOf(rs.getLong(1)), args);
        return values.isEmpty() ? OptionalLong.empty() : OptionalLong.of(values.get(0).longValue());
    }

    @Override
    public Optional<String> queryString(String sql, Object... args) {
        List<String> values = query(sql, rs -> rs.getString(1), args);
        return values.isEmpty() ? Optional.<String>empty() : Optional.ofNullable(values.get(0));
    }

    @Override
    public int update(String sql, Object... args) {
        String statement = normalize(sql);
        executedSql.add(statement);
        guardCrossDatabase(statement);

        Matcher insert = INSERT.matcher(statement);
        if (insert.matches()) {
            Table table = requireTable(insert.group(1));
            List<String> columns = splitColumns(insert.group(2));
            Object[] row = new Object[table.columns.size()];
            if (args.length != columns.size()) {
                throw new IllegalStateException("<" + instanceName + "> INSERT 参数个数不符：sql=" + statement);
            }
            for (int i = 0; i < columns.size(); i++) {
                row[columnIndex(table, columns.get(i))] = args[i];
            }
            table.rows.add(row);
            return 1;
        }

        Matcher update = UPDATE.matcher(statement);
        if (update.matches()) {
            Table table = requireTable(update.group(1));
            List<Condition> assignments = parseAssignments(table, update.group(2));
            List<Condition> conditions = parseConditions(table, update.group(3));
            int updated = 0;
            for (Object[] row : table.rows) {
                // WHERE 的参数排在 SET 的参数之后，所以条件游标从 assignments.size() 开始
                if (!matches(row, conditions, args, new int[]{assignments.size()})) {
                    continue;
                }
                for (int i = 0; i < assignments.size(); i++) {
                    row[assignments.get(i).index] = args[i];
                }
                updated++;
            }
            return updated;
        }

        Matcher delete = DELETE.matcher(statement);
        if (delete.matches()) {
            Table table = requireTable(delete.group(1));
            List<Condition> conditions = parseConditions(table, delete.group(2));
            int before = table.rows.size();
            List<Object[]> kept = new ArrayList<Object[]>();
            for (Object[] row : table.rows) {
                if (!matches(row, conditions, args, new int[]{0})) {
                    kept.add(row);
                }
            }
            table.rows.clear();
            table.rows.addAll(kept);
            return before - kept.size();
        }
        throw unsupported(statement);
    }

    @Override
    public int[] batch(String sql, List<Object[]> batchArgs) {
        if (batchArgs == null || batchArgs.isEmpty()) {
            return new int[0];
        }
        int[] counts = new int[batchArgs.size()];
        for (int i = 0; i < batchArgs.size(); i++) {
            counts[i] = update(sql, batchArgs.get(i));
        }
        return counts;
    }

    // ------------------------------------------------------------------ 解析

    private static String normalize(String sql) {
        if (sql == null) {
            throw new IllegalArgumentException("sql 不能为 null");
        }
        return sql.replaceAll("\\s+", " ").trim();
    }

    private void guardCrossDatabase(String statement) {
        if (CROSS_DB.matcher(statement).find()) {
            throw new IllegalStateException("<" + instanceName + "> 拒绝跨库 SQL：" + statement
                    + "。源与目标是两个独立实例，跨库语句只在「同一台服务器」的开发环境里能跑通");
        }
    }

    private static IllegalStateException unsupported(String statement) {
        return new IllegalStateException("内存库不支持这条 SQL：" + statement);
    }

    private static List<String> splitColumns(String text) {
        List<String> columns = new ArrayList<String>();
        for (String part : text.split(",")) {
            columns.add(part.trim());
        }
        return columns;
    }

    private List<Condition> parseConditions(Table table, String text) {
        List<Condition> conditions = new ArrayList<Condition>();
        if (text == null || text.isBlank()) {
            return conditions;
        }
        for (String part : text.split("(?i)\\s+and\\s+")) {
            Matcher matcher = CONDITION.matcher(part.trim());
            if (!matcher.matches()) {
                throw new IllegalStateException("内存库只支持「列 = ?」形式的条件：" + part);
            }
            conditions.add(new Condition(columnIndex(table, matcher.group(1))));
        }
        return conditions;
    }

    private List<Condition> parseAssignments(Table table, String text) {
        List<Condition> assignments = new ArrayList<Condition>();
        for (String part : text.split(",")) {
            Matcher matcher = CONDITION.matcher(part.trim());
            if (!matcher.matches()) {
                throw new IllegalStateException("内存库只支持「列 = ?」形式的赋值：" + part);
            }
            assignments.add(new Condition(columnIndex(table, matcher.group(1))));
        }
        return assignments;
    }

    private static boolean matches(Object[] row, List<Condition> conditions, Object[] args, int[] cursor) {
        for (Condition condition : conditions) {
            Object expected = args[cursor[0]++];
            if (!equalsValue(row[condition.index], expected)) {
                return false;
            }
        }
        return true;
    }

    private Table requireTable(String name) {
        Table table = tables.get(name);
        if (table == null) {
            throw new IllegalStateException("<" + instanceName + "> 没有这张表：" + name
                    + " 已有=" + tables.keySet());
        }
        return table;
    }

    private static int columnIndex(Table table, String column) {
        for (int i = 0; i < table.columns.size(); i++) {
            if (table.columns.get(i).equalsIgnoreCase(column)) {
                return i;
            }
        }
        throw new IllegalStateException("表里没有这一列：column=" + column + " 实际=" + table.columns);
    }

    private static boolean equalsValue(Object actual, Object expected) {
        if (actual == null || expected == null) {
            return actual == expected;
        }
        if (actual instanceof Number && expected instanceof Number) {
            return ((Number) actual).longValue() == ((Number) expected).longValue();
        }
        return actual.equals(expected);
    }

    private static int compareValues(Object left, Object right) {
        if (left == right) {
            return 0;
        }
        if (left == null) {
            return -1;
        }
        if (right == null) {
            return 1;
        }
        if (left instanceof Number && right instanceof Number) {
            return Long.compare(((Number) left).longValue(), ((Number) right).longValue());
        }
        return String.valueOf(left).compareTo(String.valueOf(right));
    }

    private static <T> T mapRow(List<String> columns, Object[] row, RowMapper<T> mapper) {
        try {
            return mapper.map(resultSet(columns, row));
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("RowMapper 抛了 SQLException", e);
        }
    }

    // ------------------------------------------------------------------ 假 ResultSet

    private static ResultSet resultSet(List<String> columns, Object[] row) {
        ResultSetMetaData metaData = metaData(columns);
        InvocationHandler handler = (proxy, method, args) -> {
            switch (method.getName()) {
                case "getMetaData":
                    return metaData;
                case "getObject":
                    return cell(row, columns, args[0]);
                case "getString":
                    Object value = cell(row, columns, args[0]);
                    return value == null ? null : String.valueOf(value);
                case "getLong":
                    Object asLong = cell(row, columns, args[0]);
                    return asLong == null ? 0L : ((Number) asLong).longValue();
                case "getInt":
                    Object asInt = cell(row, columns, args[0]);
                    return asInt == null ? 0 : ((Number) asInt).intValue();
                case "wasNull":
                    return Boolean.FALSE;
                case "isClosed":
                    return Boolean.FALSE;
                case "close":
                    return null;
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                case "toString":
                    return "InMemoryResultSet" + Arrays.toString(row);
                default:
                    return defaultValue(method.getReturnType());
            }
        };
        return (ResultSet) Proxy.newProxyInstance(InMemorySqlExecutor.class.getClassLoader(),
                new Class<?>[]{ResultSet.class}, handler);
    }

    private static ResultSetMetaData metaData(List<String> columns) {
        InvocationHandler handler = (proxy, method, args) -> {
            switch (method.getName()) {
                case "getColumnCount":
                    return Integer.valueOf(columns.size());
                case "getColumnName":
                case "getColumnLabel":
                    return columns.get(((Number) args[0]).intValue() - 1);
                case "getColumnType":
                    return Integer.valueOf(java.sql.Types.OTHER);
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                case "toString":
                    return "InMemoryMetaData" + columns;
                default:
                    return defaultValue(method.getReturnType());
            }
        };
        return (ResultSetMetaData) Proxy.newProxyInstance(InMemorySqlExecutor.class.getClassLoader(),
                new Class<?>[]{ResultSetMetaData.class}, handler);
    }

    private static Object cell(Object[] row, List<String> columns, Object selector) {
        int index;
        if (selector instanceof Number) {
            index = ((Number) selector).intValue() - 1;
        } else {
            index = -1;
            for (int i = 0; i < columns.size(); i++) {
                if (columns.get(i).equalsIgnoreCase(String.valueOf(selector))) {
                    index = i;
                    break;
                }
            }
            if (index < 0) {
                throw new IllegalStateException("没有这一列：" + selector);
            }
        }
        return row[index];
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return Boolean.FALSE;
        }
        if (type == char.class) {
            return Character.valueOf('\0');
        }
        if (type == byte.class) {
            return Byte.valueOf((byte) 0);
        }
        if (type == short.class) {
            return Short.valueOf((short) 0);
        }
        if (type == int.class) {
            return Integer.valueOf(0);
        }
        if (type == long.class) {
            return Long.valueOf(0L);
        }
        if (type == float.class) {
            return Float.valueOf(0f);
        }
        if (type == double.class) {
            return Double.valueOf(0d);
        }
        return null;
    }

    /** 一列条件/赋值。 */
    private static final class Condition {

        private final int index;

        private Condition(int index) {
            this.index = index;
        }
    }

    /** 一张表。 */
    private static final class Table {

        private final List<String> columns;

        private final List<Object[]> rows = new ArrayList<Object[]>();

        private Table(List<String> columns) {
            this.columns = columns;
        }
    }
}
