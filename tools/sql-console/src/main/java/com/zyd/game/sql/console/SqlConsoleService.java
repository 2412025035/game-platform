package com.zyd.game.sql.console;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <b>控制台的业务层</b>：把「连接配置 / 会话 / 历史 / 结果快照」四件事拼成页面要的操作。
 *
 * <h2>自动连接</h2>
 * 点「执行」时如果目标连接还没连，先自动连一次 —— 页面不必要求「先点连接再点执行」，
 * 那是两步操作里最容易忘的一步（忘了只会得到一句「尚未连接」）。
 *
 * <h2>执行结果去哪</h2>
 * 页面预览拿到的是「取回的前 N 行」（{@code --max-rows}）；服务端<b>不保留结果集</b>，
 * 只记「哪个连接、哪条语句、是不是查询」（{@link ResultIndex}，最近 20 次，几十字节一条）。
 * 导出 CSV 时重新执行那条查询并流式写出，所以导出包含全部行，内存只随一行增长。
 * 摘要写进 {@link HistoryStore}（最近 300 条，落盘）。两者都<b>不记录口令</b>。
 *
 * <h2>批量改结构</h2>
 * {@link DdlService} 复用 {@code ops-toolkit} 的 DDL 引擎（与 {@code DdlBatchMain} 同一份代码）：
 * 分片范围从资源库发现多实例上的 {@code user_z*} / {@code zone_u*}，单库范围连目标实例；
 * 计划为空即失败，单库失败即停并列出剩余目标。
 *
 * <p><b>并发</b>：本类无共享可变状态（计数器是原子的），同一连接的串行由
 * {@link SqlSessions} 的实现保证。
 */
public final class SqlConsoleService implements AutoCloseable {

    private final ProfileStore profiles;
    private final HistoryStore history;
    private final ResultIndex results;
    private final SqlSessions sessions;
    private final DdlService ddl;
    private final int maxRows;
    private final int timeoutSeconds;
    private final AtomicLong counter = new AtomicLong();

    public SqlConsoleService(ProfileStore profiles, HistoryStore history, ResultIndex results,
                             SqlSessions sessions, DdlService ddl, int maxRows, int timeoutSeconds) {
        this.profiles = profiles;
        this.history = history;
        this.results = results;
        this.sessions = sessions;
        this.ddl = ddl;
        this.maxRows = maxRows;
        this.timeoutSeconds = timeoutSeconds;
    }

    /** 每个结果集最多取多少行（页面显示与 CSV 导出共用这个上限）。 */
    public int maxRows() {
        return maxRows;
    }

    /** 单条语句超时秒数；{@code 0} = 不限制。 */
    public int timeoutSeconds() {
        return timeoutSeconds;
    }

    // ------------------------------------------------------------------ 连接配置

    public List<ConnectionProfile> profiles() {
        return profiles.all();
    }

    public ConnectionProfile saveProfile(ConnectionProfile profile) {
        ConnectionProfile saved = profiles.save(profile);
        // 改了 URL / 账号 / 口令后旧连接不能再用：断掉，下次执行按新配置重连。
        sessions.disconnect(saved.getId());
        return saved;
    }

    public void deleteProfile(String id) {
        sessions.disconnect(id);
        profiles.delete(id);
    }

    // ------------------------------------------------------------------ 连接

    public SqlSessions.ConnectInfo connect(String profileId) {
        return sessions.connect(profiles.find(profileId));
    }

    public void disconnect(String profileId) {
        sessions.disconnect(profileId);
    }

    public boolean isConnected(String profileId) {
        return sessions.isConnected(profileId);
    }

    public String currentDatabase(String profileId) {
        return sessions.currentDatabase(profileId);
    }

    // ------------------------------------------------------------------ 执行

    /**
     * 执行一段 SQL（可含多条语句），返回带编号的完整报告，并把摘要写进历史。
     *
     * @throws IllegalArgumentException SQL 为空 / 连接配置不存在 / 没有可执行语句
     * @throws IllegalStateException    连不上或执行失败（单条语句的 SQL 错误不算，
     *                                  它落在报告的 {@code error} 字段里）
     */
    public ExecutionReport execute(String profileId, String sql) {
        if (sql == null || sql.isBlank()) {
            throw new IllegalArgumentException("SQL 为空");
        }
        ConnectionProfile profile = profiles.find(profileId);
        if (!sessions.isConnected(profileId)) {
            sessions.connect(profile);
        }
        SqlSessions.Execution execution = sessions.execute(profileId, sql, maxRows, timeoutSeconds);
        ExecutionReport report = new ExecutionReport(
                "r" + counter.incrementAndGet(),
                profileId,
                profile.getName(),
                execution.database(),
                System.currentTimeMillis(),
                execution.elapsedMs(),
                execution.statements(),
                execution.failedIndex(),
                execution.error());
        results.put(report.resultId(), profileId, execution.statements());
        history.add(toHistory(report, sql));
        return report;
    }

    /** 最近的历史（最新在前）。 */
    public List<HistoryEntry> history() {
        return history.list();
    }

    public void clearHistory() {
        history.clear();
    }

    // ------------------------------------------------------------------ 批量改结构（DDL）

    /** 全部作用范围（来自 {@code DdlScope}，随 ops-toolkit 演进，不在这里硬编码）。 */
    public List<DdlService.ScopeInfo> ddlScopes() {
        return ddl.scopes();
    }

    /** 只发现、不执行：与 {@code DdlBatchMain --dry-run} 等价。 */
    public DdlService.PlanView ddlPlan(String profileId, String scope, String appScopes) {
        return ddl.plan(profiles.find(profileId), scope, appScopes);
    }

    /** 执行幂等 DDL：分片范围连资源库，单库范围连目标实例。 */
    public DdlService.RunView ddlRun(String profileId, String scope, String appScopes, String sql) {
        return ddl.run(profiles.find(profileId), scope, appScopes, sql);
    }

    // ------------------------------------------------------------------ 导出

    /**
     * 流式导出某次执行里的一个查询结果：<b>重新执行那条 SQL</b>，边读边把 CSV 交给 {@code sink}。
     *
     * <h4>为什么重新执行</h4>
     * 页面预览只取回 {@code --max-rows} 行，拿它导出就是导出被截断的数据；而把整张结果集留在
     * 内存里等用户点导出，正是「1 万行宽表 × 20 次 ≈ 760 MB」那种 OOM 的来源。
     * 重新执行 + 流式写出的代价是「导出的是导出那一刻的数据」，页面上写明了这一点。
     *
     * <h4>只导出查询</h4>
     * 写语句（UPDATE / DELETE）重放会第二次改数据，所以拒绝。
     *
     * @throws IllegalArgumentException 编号过期 / 序号不存在 / 不是查询语句
     * @throws IllegalStateException    连不上或执行失败（此时尚未写出任何内容）
     */
    public void exportTo(String resultId, int index, CsvSink sink) throws IOException {
        ResultIndex.StatementInfo info = results.get(resultId, index);
        if (!info.query()) {
            throw new IllegalArgumentException("这条语句没有查询结果，不能导出 CSV");
        }
        if (!sessions.isConnected(info.profileId())) {
            sessions.connect(profiles.find(info.profileId()));
        }
        sessions.stream(info.profileId(), info.sql(), new SqlSessions.CsvStream() {
            @Override
            public void start(List<String> columns) throws IOException {
                sink.write(CsvWriter.header(columns));
            }

            @Override
            public void row(List<String> cells) throws IOException {
                sink.write(CsvWriter.line(cells));
            }
        });
    }

    /** 导出出口：每次拿到一段 CSV 文本（表头或一行）。实现方负责编码与写出。 */
    @FunctionalInterface
    public interface CsvSink {
        void write(String chunk) throws IOException;
    }

    @Override
    public void close() {
        sessions.close();
    }

    // ------------------------------------------------------------------ 内部

    private static HistoryEntry toHistory(ExecutionReport report, String sql) {
        HistoryEntry entry = new HistoryEntry();
        entry.setAt(report.at());
        entry.setProfileId(report.profileId());
        entry.setProfileName(report.profileName());
        entry.setDatabase(report.database());
        entry.setSql(sql);
        entry.setElapsedMs(report.elapsedMs());
        entry.setOk(report.ok());
        entry.setSummary(summaryOf(report));
        entry.setError(report.error() == null ? "" : report.error());
        return entry;
    }

    private static String summaryOf(ExecutionReport report) {
        int rows = 0;
        int updates = 0;
        for (StatementResult statement : report.statements()) {
            if (statement.columns() != null) {
                rows += statement.rows().size();
            } else if (statement.updateCount() >= 0) {
                updates += statement.updateCount();
            }
        }
        StringBuilder summary = new StringBuilder();
        summary.append(report.statements().size()).append(" 条语句");
        if (rows > 0) {
            summary.append(" · ").append(rows).append(" 行");
        }
        if (updates > 0) {
            summary.append(" · 影响 ").append(updates).append(" 行");
        }
        if (!report.ok()) {
            summary.append(" · 第 ").append(report.failedIndex() + 1).append(" 条失败");
        }
        return summary.toString();
    }
}
