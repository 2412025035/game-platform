package com.zyd.game.gameserver.ops.ddl;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * <b>按计划执行</b>：逐实例、逐库，把全部脚本的语句按顺序交给 {@link DdlStatementRunner}。
 *
 * <h2>为什么「单库失败即停」</h2>
 * 脚本是幂等的，所以「停下」不会让已成功的库变坏；而继续跑会掩盖失败 ——
 * 运维看到一屏 OK，最后才看到一行 FAIL，很容易漏读。停下并把「剩余未执行」列出来，
 * 修好后整批重跑即可。
 *
 * <h2>为什么语句列表只算一次</h2>
 * 每个库执行的是同一批脚本。切分一次、复用给所有目标，既省时间，也保证
 * 「第 N 条语句」在所有库上的含义一致（报告里的序号可直接对照脚本）。
 *
 * <p><b>并发</b>：无状态（只持执行器），可共享；执行本身是串行的。
 */
public final class DdlExecutor {

    private final DdlStatementRunner runner;

    public DdlExecutor(DdlStatementRunner runner) {
        this.runner = Objects.requireNonNull(runner, "runner");
    }

    /**
     * 执行。
     *
     * @param plan   目标计划
     * @param scope  作用范围（只用于报告）
     * @param scripts 脚本（按顺序）
     * @return 报告（<b>不抛</b>执行期异常：失败写进报告，由调用方决定退出码）
     */
    public DdlReport execute(DdlPlan plan, DdlScope scope, List<DdlScript> scripts) {
        LocalDateTime startedAt = LocalDateTime.now();
        long startNanos = System.nanoTime();
        List<String> allStatements = flatten(scripts);
        List<DdlReport.Target> succeeded = new ArrayList<DdlReport.Target>();
        List<DdlReport.Target> remaining = new ArrayList<DdlReport.Target>();
        DdlReport.Failure failure = null;
        for (DdlInstance instance : plan.instances()) {
            for (String database : plan.databasesOf(instance)) {
                DdlReport.Target target = new DdlReport.Target(instance.displayName(), database);
                if (failure != null) {
                    remaining.add(target);
                    continue;
                }
                // 按（脚本 × 库）过滤：--scope=all 时 user_z 的脚本不能跑到 zone_u* 上。
                List<String> statements = statementsFor(scripts, database);
                if (statements.isEmpty()) {
                    succeeded.add(target);
                    continue;
                }
                try {
                    runner.run(instance, database, statements);
                    succeeded.add(target);
                } catch (Exception e) {
                    failure = new DdlReport.Failure(target, describe(e));
                }
            }
        }
        Duration elapsed = Duration.ofNanos(System.nanoTime() - startNanos);
        return new DdlReport(plan, scope.cliValue(), scriptNames(scripts), allStatements.size(),
                succeeded, failure, remaining, startedAt, elapsed);
    }

    /** 只取「目标库 = database」的那些脚本的语句（顺序仍按脚本顺序）。 */
    static List<String> statementsFor(List<DdlScript> scripts, String database) {
        List<String> statements = new ArrayList<String>();
        for (DdlScript script : scripts) {
            if (script.appliesTo(database)) {
                statements.addAll(SqlStatementSplitter.split(script.text()));
            }
        }
        return statements;
    }

    /** 把全部脚本的语句按脚本顺序拼起来（同一库内顺序执行）。 */
    static List<String> flatten(List<DdlScript> scripts) {
        List<String> statements = new ArrayList<String>();
        for (DdlScript script : scripts) {
            statements.addAll(SqlStatementSplitter.split(script.text()));
        }
        return statements;
    }

    private static List<String> scriptNames(List<DdlScript> scripts) {
        List<String> names = new ArrayList<String>(scripts.size());
        for (DdlScript script : scripts) {
            names.add(script.name());
        }
        return names;
    }

    /** 异常摘要：{@code 类型: 消息}；消息为空时只留类型（否则报告里会出现「null」）。 */
    private static String describe(Exception e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            return e.getClass().getSimpleName();
        }
        return e.getClass().getSimpleName() + ": " + message;
    }
}
