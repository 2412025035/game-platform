package com.zyd.game.sql.console;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用例用的假会话：不连数据库，返回预设结果。
 *
 * <p>它存在的理由：路由、JSON 形状、历史、导出这些上层逻辑不需要真实数据库就能验证；
 * 真正连库的部分由 {@link JdbcSqlSessions} 承担，只能手工验证。
 */
final class FakeSqlSessions implements SqlSessions {

    private final Map<String, ConnectionProfile> connected = new LinkedHashMap<String, ConnectionProfile>();
    private final List<String> executedSql = new ArrayList<String>();

    /** 下一次 {@link #execute} 返回什么。 */
    SqlSessions.Execution next = new SqlSessions.Execution(
            List.of(new StatementResult(0, "select 1", 3,
                    List.of("v"), List.of(List.of("1")), -1, false, null)),
            "testdb", 5, -1, null);

    /** 置 true 时 {@link #connect} 抛错（用例验证 400 响应）。 */
    boolean failConnect;

    /** 被调用 connect 的次数。 */
    int connectCount;

    /** 导出（{@link #stream}）返回的列与行。 */
    List<String> exportColumns = List.of("v");
    List<List<String>> exportRows = List.of(List.of("1"));

    /** 被导出（{@link #stream}）的 SQL，按调用顺序。 */
    final List<String> streamedSql = new ArrayList<String>();

    @Override
    public ConnectInfo connect(ConnectionProfile profile) {
        connectCount++;
        if (failConnect) {
            throw new IllegalStateException("连接失败：测试里故意失败");
        }
        connected.put(profile.getId(), profile.copy());
        return new ConnectInfo("testdb", "MariaDB test-1.0");
    }

    @Override
    public void disconnect(String profileId) {
        connected.remove(profileId);
    }

    @Override
    public boolean isConnected(String profileId) {
        return connected.containsKey(profileId);
    }

    @Override
    public String currentDatabase(String profileId) {
        return connected.containsKey(profileId) ? "testdb" : "";
    }

    @Override
    public Execution execute(String profileId, String sql, int maxRows, int timeoutSeconds) {
        if (!connected.containsKey(profileId)) {
            throw new IllegalStateException("尚未连接：请先在左侧选择连接并点「连接」");
        }
        executedSql.add(sql);
        return next;
    }

    @Override
    public void stream(String profileId, String sql, CsvStream sink) throws java.io.IOException {
        if (!connected.containsKey(profileId)) {
            throw new IllegalStateException("尚未连接：请重新连接后再导出");
        }
        streamedSql.add(sql);
        sink.start(exportColumns);
        for (List<String> row : exportRows) {
            sink.row(row);
        }
    }

    @Override
    public void close() {
        connected.clear();
    }

    List<String> executedSql() {
        return executedSql;
    }
}
