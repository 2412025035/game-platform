package com.zyd.game.gameserver.ops.ddl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/**
 * {@link DdlExecutor} 的执行顺序、失败即停与报告内容。
 *
 * <h2>为什么「失败即停」要单独钉</h2>
 * 继续执行会掩盖失败：一屏 OK 之后才有一行 FAIL，很容易漏读。而且脚本幂等，
 * 停下不会让已成功的库变坏 —— 修好整批重跑即可。若实现成「继续跑」，
 * 报告里的「剩余未执行」永远是空的，运维就失去了断点续跑的依据。
 *
 * <h2>敏感性（1:1）</h2>
 * 把失败分支里的「置 failure」去掉（继续跑）→
 * {@link #stopsAtTheFirstFailureAndListsTheRest()} 红。
 */
public class DdlExecutorTest {

    private static DdlInstance instance(String host) {
        return DdlInstance.of("jdbc:mysql://" + host + ":3306/", "ddl", "pwd");
    }

    private static DdlPlan plan() {
        java.util.Map<DdlInstance, List<String>> raw = new java.util.LinkedHashMap<DdlInstance, List<String>>();
        raw.put(instance("db1"), List.of("user_z7", "user_z8"));
        raw.put(instance("db2"), List.of("user_z9"));
        return DdlPlan.of(raw);
    }

    private static List<DdlScript> scripts() {
        return List.of(
                DdlScript.ofExplicit("a.sql", "CREATE TABLE IF NOT EXISTS t (id INT);",
                        DdlScript.SHARD_USER, true),
                DdlScript.ofExplicit("b.sql", "SELECT 1;", DdlScript.SHARD_USER, true));
    }

    /** 记录调用顺序的假执行器；{@code failOn} 指定在哪个库上抛异常。 */
    private static final class RecordingRunner implements DdlStatementRunner {

        private final List<String> calls = new ArrayList<String>();

        private final String failOn;

        private RecordingRunner(String failOn) {
            this.failOn = failOn;
        }

        @Override
        public void run(DdlInstance instance, String database, List<String> statements) throws Exception {
            calls.add(instance.displayName() + "/" + database + ":" + statements.size());
            if (database.equals(failOn)) {
                throw new java.sql.SQLException("第 1/2 条语句失败：db=" + database + " sql=BOOM");
            }
        }
    }

    @Test
    public void executesEveryTargetInPlanOrderWithFlattenedStatements() {
        RecordingRunner runner = new RecordingRunner(null);

        DdlReport report = new DdlExecutor(runner).execute(plan(), DdlScope.USER, scripts());

        assertEquals("实例按 host:port、库按名字升序；语句是两份脚本拼起来的 2 条",
                List.of("db1:3306/user_z7:2", "db1:3306/user_z8:2", "db2:3306/user_z9:2"), runner.calls);
        assertTrue(report.ok());
        assertEquals(3, report.succeeded().size());
        assertNull(report.failure());
        assertTrue(report.remaining().isEmpty());
    }

    @Test
    public void stopsAtTheFirstFailureAndListsTheRest() {
        RecordingRunner runner = new RecordingRunner("user_z8");

        DdlReport report = new DdlExecutor(runner).execute(plan(), DdlScope.USER, scripts());

        assertEquals("失败后不再调用执行器", List.of("db1:3306/user_z7:2", "db1:3306/user_z8:2"), runner.calls);
        assertFalse(report.ok());
        assertEquals(1, report.succeeded().size());
        assertEquals("user_z7", report.succeeded().get(0).database());
        assertEquals("user_z8", report.failure().target().database());
        assertEquals("剩余未执行只包含失败之后的目标",
                List.of("db2:3306/user_z9"), List.of(report.remaining().get(0).display()));
    }

    @Test
    public void reportCarriesTheOriginalErrorAndRerunHint() {
        RecordingRunner runner = new RecordingRunner("user_z7");

        DdlReport report = new DdlExecutor(runner).execute(plan(), DdlScope.USER, scripts());
        String text = String.join("\n", report.lines());

        assertTrue("原始错误必须进报告（含第几条语句）：" + text, text.contains("第 1/2 条语句失败"));
        assertTrue("要说明可以整批重跑：" + text, text.contains("整批重跑"));
        assertTrue(text.contains("剩余未执行（2）"));
        assertFalse("报告里不能出现口令", text.contains("pwd"));
    }

    @Test
    public void emptyPlanProducesAnOkEmptyReport() {
        DdlReport report = new DdlExecutor(new RecordingRunner(null))
                .execute(DdlPlan.empty(), DdlScope.ALL, scripts());

        assertTrue("空计划本身不算失败（由 CLI 决定「空即拒绝」）", report.ok());
        assertEquals(0, report.succeeded().size());
        assertEquals(0, report.remaining().size());
    }

    @Test
    public void flattenKeepsScriptOrder() {
        List<String> statements = DdlExecutor.flatten(List.of(
                DdlScript.ofExplicit("1.sql", "A;", "resource", false),
                DdlScript.ofExplicit("2.sql", "B;C", "resource", false)));

        assertEquals(List.of("A", "B", "C"), statements);
    }

    /**
     * {@code --scope=all} 时，{@code user_z} 的脚本不能跑到 {@code zone_u*} 上。
     *
     * <p>没有这条过滤，把整个 {@code db/schema/} 目录交给 {@code --scope=all} 会把玩家表建到
     * 每个单元库上 —— 不报错、结构全错。
     */
    @Test
    public void scriptsOnlyRunOnTheirOwnDatabases() {
        java.util.Map<DdlInstance, List<String>> raw =
                new java.util.LinkedHashMap<DdlInstance, List<String>>();
        raw.put(instance("db1"), List.of("user_z7", "zone_u18"));
        DdlPlan mixedPlan = DdlPlan.of(raw);
        RecordingRunner runner = new RecordingRunner(null);
        DdlExecutor executor = new DdlExecutor(runner);

        executor.execute(mixedPlan, DdlScope.ALL, List.of(
                DdlScript.ofExplicit("20-user_z.schema.sql", "CREATE TABLE u (id INT);",
                        DdlScript.SHARD_USER, true),
                DdlScript.ofExplicit("21-zone_u.schema.sql", "CREATE TABLE z (id INT);",
                        DdlScript.SHARD_ZONE, true)));

        assertEquals(2, runner.calls.size());
        assertEquals("user_z7 只跑玩家脚本", "db1:3306/user_z7:1", runner.calls.get(0));
        assertEquals("zone_u18 只跑单元脚本", "db1:3306/zone_u18:1", runner.calls.get(1));
    }
}
