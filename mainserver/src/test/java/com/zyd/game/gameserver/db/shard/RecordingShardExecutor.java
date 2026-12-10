package com.zyd.game.gameserver.db.shard;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;

import com.zyd.game.jdbc.RowMapper;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>按分片记账的假执行器</b>：记录收到的 SQL 与参数，不连库。
 *
 * <p><b>为什么够用</b>：分片用例要证明的是「哪一行落到了哪个分片」，不是 SQL 语义。
 * 所以这里只做两件事：把 {@code update} 的调用记下来、按需给
 * {@code user_item_command} 的查询返回一行（用动态代理造一个最小 {@link ResultSet}）。
 *
 * <p><b>不实现 SQL 解析</b>：一旦开始解析 SQL，用例就变成了「第二个实现」，
 * 它的 bug 会伪装成被测代码的 bug。
 */
public final class RecordingShardExecutor implements SqlExecutor {

    /** 一次 {@code update} 调用。 */
    public record UpdateCall(String sql, Object[] args) {
    }

    /** 一次查询调用。 */
    public record QueryCall(String sql, Object[] args) {
    }

    private final String name;

    private final List<UpdateCall> updates = Collections.synchronizedList(new ArrayList<UpdateCall>());

    private final List<QueryCall> queries = Collections.synchronizedList(new ArrayList<QueryCall>());

    /** {@code user_item_command} 的行：commandId → 列值。 */
    private final Map<String, Map<String, Object>> commandRows =
            new ConcurrentHashMap<String, Map<String, Object>>();

    public RecordingShardExecutor(String name) {
        this.name = name;
    }

    public String name() {
        return name;
    }

    public List<UpdateCall> updates() {
        synchronized (updates) {
            return new ArrayList<UpdateCall>(updates);
        }
    }

    public List<QueryCall> queries() {
        synchronized (queries) {
            return new ArrayList<QueryCall>(queries);
        }
    }

    /** 造一行 {@code user_item_command}，供 {@code find} 查到。 */
    public void seedCommandRow(String commandId, long userId, String digest, String result, long createdAtMs) {
        Map<String, Object> row = new LinkedHashMap<String, Object>();
        row.put("UserId", userId);
        row.put("PayloadDigest", digest);
        row.put("Result", result);
        row.put("CreatedAtMs", createdAtMs);
        commandRows.put(commandId, row);
    }

    @Override
    public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
        queries.add(new QueryCall(sql, copy(args)));
        return new ArrayList<T>();
    }

    @Override
    public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... args) {
        queries.add(new QueryCall(sql, copy(args)));
        if (sql.contains("FROM user_item_command")) {
            String commandId = (String) args[0];
            long userId = ((Number) args[1]).longValue();
            Map<String, Object> row = commandRows.get(commandId);
            if (row == null || ((Number) row.get("UserId")).longValue() != userId) {
                return Optional.empty();
            }
            try {
                return Optional.ofNullable(mapper.map(resultSetOf(row)));
            } catch (Exception e) {
                throw new IllegalStateException("假结果集映射失败", e);
            }
        }
        return Optional.empty();
    }

    @Override
    public OptionalLong queryLong(String sql, Object... args) {
        queries.add(new QueryCall(sql, copy(args)));
        return OptionalLong.empty();
    }

    @Override
    public Optional<String> queryString(String sql, Object... args) {
        queries.add(new QueryCall(sql, copy(args)));
        return Optional.empty();
    }

    @Override
    public int update(String sql, Object... args) {
        updates.add(new UpdateCall(sql, copy(args)));
        return 1;
    }

    @Override
    public int[] batch(String sql, List<Object[]> batchArgs) {
        for (Object[] args : batchArgs) {
            updates.add(new UpdateCall(sql, copy(args)));
        }
        int[] counts = new int[batchArgs.size()];
        java.util.Arrays.fill(counts, 1);
        return counts;
    }

    private static Object[] copy(Object[] args) {
        return args == null ? new Object[0] : args.clone();
    }

    /** 最小 {@link ResultSet}：只支持按列名取 Long / String / Integer 与 {@code wasNull}。 */
    private static ResultSet resultSetOf(Map<String, Object> row) {
        InvocationHandler handler = (proxy, method, args) -> {
            switch (method.getName()) {
                case "next":
                    return true;
                case "wasNull":
                    return false;
                case "close":
                    return null;
                case "getLong": {
                    Object value = row.get((String) args[0]);
                    return value == null ? 0L : ((Number) value).longValue();
                }
                case "getInt": {
                    Object value = row.get((String) args[0]);
                    return value == null ? 0 : ((Number) value).intValue();
                }
                case "getString": {
                    Object value = row.get((String) args[0]);
                    return value == null ? null : String.valueOf(value);
                }
                case "toString":
                    return "FakeResultSet" + row;
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    return defaultValue(method.getReturnType());
            }
        };
        return (ResultSet) Proxy.newProxyInstance(RecordingShardExecutor.class.getClassLoader(),
                new Class<?>[]{ResultSet.class}, handler);
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive() || type == void.class) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == double.class) {
            return 0d;
        }
        if (type == float.class) {
            return 0f;
        }
        if (type == char.class) {
            return (char) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == short.class) {
            return (short) 0;
        }
        return 0;
    }
}
