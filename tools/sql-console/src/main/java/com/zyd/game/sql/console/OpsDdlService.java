package com.zyd.game.sql.console;

import com.zyd.game.gameserver.ops.ddl.DdlExecutor;
import com.zyd.game.gameserver.ops.ddl.DdlInstance;
import com.zyd.game.gameserver.ops.ddl.DdlPlan;
import com.zyd.game.gameserver.ops.ddl.DdlReport;
import com.zyd.game.gameserver.ops.ddl.DdlScope;
import com.zyd.game.gameserver.ops.ddl.DdlScript;
import com.zyd.game.gameserver.ops.ddl.DdlTargetDiscovery;
import com.zyd.game.gameserver.ops.ddl.JdbcConnectionFactory;
import com.zyd.game.gameserver.ops.ddl.JdbcDatabaseScanner;
import com.zyd.game.gameserver.ops.ddl.JdbcDdlStatementRunner;
import com.zyd.game.gameserver.ops.ddl.SqlStatementSplitter;
import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * {@link DdlService} 的生产实现：<b>直接复用 {@code ops-toolkit} 的 DDL 引擎</b>
 * （{@code DdlScope} / {@code DdlTargetDiscovery} / {@code DdlExecutor} / {@code DdlReport}）。
 *
 * <h2>为什么复用而不是重写</h2>
 * 分片库的实例来自资源库的 {@code LogicDbSource} / {@code PhysicalDbSource}，读取要走
 * {@code mainserver} 的 {@code ResourceDbConfigLoader}（含 URL 占位替换与口令解密）。
 * 自己重写等于再实现一遍那份逻辑，而且两边的「哪些库该处理」迟早会给出两个答案。
 * 复用的代价是依赖变大（见 {@code pom.xml} 顶部注释），换来的是与 {@code DdlBatchMain}
 * <b>同一套语义</b>：同样的 scope、同样的空计划即失败、同样的「单库失败即停 + 剩余清单」。
 *
 * <h2>与 {@code DdlBatchMain} 的差别（只在入口层）</h2>
 * <ul>
 *   <li>脚本来自页面文本，不是 {@code --sql} 文件；</li>
 *   <li>报告不落盘（页面直接展示），但内容与 CLI 的报告正文同源（{@code report.lines()}）；</li>
 *   <li>没有 {@code --dry-run} 开关：计划预览是单独一次调用（{@link #plan}）。</li>
 * </ul>
 *
 * <p><b>并发</b>：无状态；每次调用自建连接，执行完即关。
 */
public final class OpsDdlService implements DdlService {

    @Override
    public List<ScopeInfo> scopes() {
        List<ScopeInfo> scopes = new ArrayList<ScopeInfo>();
        for (DdlScope scope : DdlScope.values()) {
            scopes.add(new ScopeInfo(scope.cliValue(), scope.isSharded(), scope.databases()));
        }
        return scopes;
    }

    @Override
    public PlanView plan(ConnectionProfile profile, String scopeValue, String appScopes) {
        DdlScope scope = DdlScope.parse(scopeValue);
        DdlPlan plan = discover(profile, scope, splitAppScopes(appScopes));
        if (plan.isEmpty()) {
            throw new IllegalArgumentException(emptyPlanMessage(scope));
        }
        return new PlanView(scope.cliValue(), scope.isSharded(), targets(plan), plan.databaseCount(),
                plan.describe());
    }

    @Override
    public RunView run(ConnectionProfile profile, String scopeValue, String appScopes, String sql) {
        DdlScope scope = DdlScope.parse(scopeValue);
        if (sql == null || sql.isBlank()) {
            throw new IllegalArgumentException("脚本为空");
        }
        List<String> statements = new ArrayList<String>(SqlStatementSplitter.split(sql));
        if (statements.isEmpty()) {
            throw new IllegalArgumentException("脚本里没有任何可执行语句（空文件 / 全是注释都会被拒绝）");
        }
        rejectUseStatements(scope, statements);
        DdlPlan plan = discover(profile, scope, splitAppScopes(appScopes));
        if (plan.isEmpty()) {
            throw new IllegalArgumentException(emptyPlanMessage(scope));
        }

        // 控制台是「粘贴 SQL」：没有文件名可解析目标库，所以显式按 scope 给目标。
        DdlScript script = DdlScript.ofExplicit("console", sql, targetOf(scope), scope.isSharded());
        JdbcConnectionFactory factory = JdbcConnectionFactory.driverManager(profile.getDriverClass());
        long started = System.nanoTime();
        DdlReport report = new DdlExecutor(new JdbcDdlStatementRunner(factory))
                .execute(plan, scope, List.of(script));
        long elapsedMs = Math.max(0L, (System.nanoTime() - started) / 1_000_000L);
        return toView(report, elapsedMs);
    }

    // ------------------------------------------------------------------ 发现

    private static DdlPlan discover(ConnectionProfile profile, DdlScope scope, String[] appScopes) {
        String url = require(profile.getUrl(), "连接 URL");
        String user = profile.getUser() == null ? "" : profile.getUser();
        String password = profile.getPassword() == null ? "" : profile.getPassword();
        if (!scope.isSharded()) {
            // 单库：不扫实例，库名由 scope 给出；连错实例会在 setCatalog 时明确失败。
            return DdlTargetDiscovery.single(new DdlInstance(url, user, password), scope);
        }
        JdbcConnectionFactory factory = JdbcConnectionFactory.driverManager(profile.getDriverClass());
        Jdbc resourceJdbc = new Jdbc(new DriverManagerDataSource(url, user, password));
        try {
            return DdlTargetDiscovery.of(resourceJdbc, appScopes, new JdbcDatabaseScanner(factory))
                    .discover(scope);
        } catch (SQLException e) {
            throw new IllegalStateException("扫描分片库失败：" + describe(e)
                    + "（分片范围的连接必须指向资源库）", e);
        }
    }

    private static String[] splitAppScopes(String appScopes) {
        if (appScopes == null || appScopes.isBlank()) {
            return new String[0];
        }
        List<String> values = new ArrayList<String>();
        for (String part : appScopes.split("[/,]")) {
            String value = part.trim();
            if (!value.isEmpty()) {
                values.add(value);
            }
        }
        return values.toArray(new String[0]);
    }

    private static String emptyPlanMessage(DdlScope scope) {
        return "计划为空：没有匹配到 " + scope.cliValue() + " 范围的库。检查："
                + "① 分片范围的连接是否指向资源库（工具从它读库组与实例地址）；"
                + "② 资源库 LogicDbSource 是否登记了 user_z* / zone_u*；"
                + "③ availableDbGroups 是否包含它们所在的库组；④ scope 是否写错";
    }

    /**
     * 拒绝含 {@code USE} 的脚本 —— 与 {@code DdlBatchMain} 同一条规则，<b>所有 scope</b> 都适用。
     *
     * <p>目标库由 scope 决定；脚本里一条 {@code USE} 会把连接切走，后续语句落到另一个库上，
     * 而报告写的还是原库，且不报错。
     */
    private static void rejectUseStatements(DdlScope scope, List<String> statements) {
        for (String statement : statements) {
            if (statement.trim().toUpperCase(Locale.ROOT).startsWith("USE ")) {
                throw new IllegalArgumentException("--scope=" + scope.cliValue()
                        + " 的脚本里不能有 USE 语句：" + statement.trim()
                        + "。目标库由 scope 决定（分片结构用 db/schema/20-user_z.schema.sql）；"
                        + "脚本自己切库会让「报告写 A、实际改 B」且不报错");
            }
        }
    }

    /** scope 对应的目标库（分片范围用前缀；单库用固定库名）。 */
    private static String targetOf(DdlScope scope) {
        return scope.isSharded()
                ? (scope == DdlScope.ZONE ? DdlScript.SHARD_ZONE : DdlScript.SHARD_USER)
                : scope.databases().get(0);
    }

    // ------------------------------------------------------------------ 视图

    private static List<Target> targets(DdlPlan plan) {
        List<Target> targets = new ArrayList<Target>();
        for (DdlInstance instance : plan.instances()) {
            for (String database : plan.databasesOf(instance)) {
                targets.add(new Target(instance.displayName(), database));
            }
        }
        return targets;
    }

    private static RunView toView(DdlReport report, long elapsedMs) {
        List<Target> succeeded = new ArrayList<Target>();
        for (DdlReport.Target target : report.succeeded()) {
            succeeded.add(new Target(target.instance(), target.database()));
        }
        List<Target> remaining = new ArrayList<Target>();
        for (DdlReport.Target target : report.remaining()) {
            remaining.add(new Target(target.instance(), target.database()));
        }
        DdlReport.Failure failure = report.failure();
        Target failedTarget = failure == null ? null
                : new Target(failure.target().instance(), failure.target().database());
        String error = failure == null ? "" : failure.error();
        return new RunView(report.ok(), report.summary(), succeeded, failedTarget, error, remaining,
                elapsedMs, report.lines());
    }

    // ------------------------------------------------------------------ 杂项

    private static String require(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " 不能为空");
        }
        return value.trim();
    }

    private static String describe(SQLException e) {
        String message = e.getMessage() == null ? e.toString() : e.getMessage();
        String state = e.getSQLState();
        return state == null || state.isEmpty() ? message : message + "（SQLState " + state + "）";
    }
}
