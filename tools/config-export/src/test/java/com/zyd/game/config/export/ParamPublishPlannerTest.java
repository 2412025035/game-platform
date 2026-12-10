package com.zyd.game.config.export;

import com.zyd.game.config.params.ParamEntry;
import org.junit.Test;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@link ParamPublishPlanner} 的用例。
 *
 * <p>这些用例守的是四条结论（每条都对应一次会静默出错的失误）：
 * 只写变化行、绝不写 {@code config_override}、遮蔽必须报告、同一份输入必须给逐字节相同的 SQL。
 */
public class ParamPublishPlannerTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    /** 2026-11-27 16:00 +08:00（固定值：报告里的时间必须可复现，不能取当前时刻） */
    private static final long NOW = 1795766400000L;

    private static ParamPublishPlan plan(
            List<ParamEntry> current, List<ParamEntry> previous, List<ParamOverride> overrides) {
        return ParamPublishPlanner.plan("dev", 12L, NOW, ZONE, current, previous, overrides);
    }

    private static ParamEntry row(String table, String key, String value) {
        return new ParamEntry(table, key, value);
    }

    private static ParamOverride override(String table, String key, String value, String operator) {
        return new ParamOverride(table, key, value, operator, "工单 A-1");
    }

    @Test
    public void onlyChangedRowsAreWritten() {
        ParamPublishPlan plan = plan(
                List.of(row("activity", "openCost", "200"),
                        row("activity", "dropRate", "0.05"),
                        row("activity", "maxLevel", "80")),
                List.of(row("activity", "openCost", "100"),
                        row("activity", "dropRate", "0.05"),
                        row("activity", "maxLevel", "80")),
                List.of());

        assertEquals("新增 0 条", 0, plan.inserted());
        assertEquals("修改 1 条", 1, plan.updated());
        assertEquals("未变 2 条", 2, plan.unchanged());
        assertTrue(plan.hasChanges());
        assertTrue("新值必须在脚本里", plan.sql().contains("'200'"));
        assertFalse("未变的键不该出现", plan.sql().contains("'80'"));
        assertFalse("旧值不该出现", plan.sql().contains("'100'"));
    }

    @Test
    public void sqlNeverTouchesOverridesTable() {
        ParamPublishPlan plan = plan(
                List.of(row("activity", "openCost", "200")),
                List.of(),
                List.of(override("activity", "openCost", "180", "张三")));

        // 只看语句行：文件头的注释会（有意地）提到这张表名，用来提醒评审「这里没有它」。
        for (String line : plan.sql().split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("--")) {
                continue;
            }
            assertFalse("导出流程不许写 GM 覆盖表（那是 GM 的独占写者）：" + trimmed,
                    trimmed.contains("config_override"));
        }
        assertTrue("但 base 表必须写", plan.sql().contains("INSERT INTO `config_param`"));
    }

    @Test
    public void maskedKeysAreReported() {
        ParamPublishPlan plan = plan(
                List.of(row("activity", "openCost", "200")),
                List.of(row("activity", "openCost", "100")),
                List.of(override("activity", "openCost", "180", "张三")));

        assertEquals("被遮蔽的键要报告", 1, plan.maskedLines().size());
        String line = plan.maskedLines().get(0);
        assertTrue("要说清是哪个键：" + line, line.startsWith("activity.openCost"));
        assertTrue("要给出旧值与新值：" + line, line.contains("base=100") && line.contains("200"));
        assertTrue("要给出谁覆盖的：" + line, line.contains("张三"));
        assertTrue("要给出覆盖值：" + line, line.contains("override=180"));
        assertTrue("报告也要进 SQL 的注释（评审时才看得到）",
                plan.sql().contains("被 override 遮蔽"));
    }

    @Test
    public void everyOverrideInTheSnapshotMasks() {
        // 2026-12-10：覆盖不再有到期时刻，文件里出现的每一行都算生效
        // （文件只应该包含 IsActive = 1 的行，见 GM 的导出约定）。
        ParamPublishPlan plan = plan(
                List.of(row("activity", "openCost", "200")),
                List.of(row("activity", "openCost", "100")),
                List.of(override("activity", "openCost", "180", "张三")));

        assertEquals("快照里的覆盖都参与遮蔽判定", 1, plan.maskedLines().size());
        assertTrue("报告里带上原因，值班时才知道该找谁：" + plan.maskedLines().get(0),
                plan.maskedLines().get(0).contains("原因是 工单 A-1"));
    }

    @Test
    public void noChangesProducesEmptySql() {
        ParamPublishPlan plan = plan(
                List.of(row("activity", "openCost", "100")),
                List.of(row("activity", "openCost", "100")),
                List.of());

        assertFalse(plan.hasChanges());
        assertEquals("没有变化就不该有 SQL（空事务会被误读成「发布成功」）", "", plan.sql());
        assertEquals(1, plan.unchanged());
    }

    @Test
    public void outputIsDeterministic() {
        List<ParamEntry> forward = new ArrayList<>(List.of(
                row("activity", "openCost", "200"),
                row("activity", "dropRate", "0.05"),
                row("shop", "refreshHour", "4")));
        List<ParamEntry> backward = new ArrayList<>(forward);
        java.util.Collections.reverse(backward);

        String a = plan(forward, List.of(), List.of()).sql();
        String b = plan(backward, List.of(), List.of()).sql();

        assertEquals("同一份数据换个顺序必须给出逐字节相同的 SQL（否则 diff 里全是顺序噪声）", a, b);
    }

    @Test
    public void duplicateKeyInSnapshotIsRejected() {
        try {
            plan(List.of(row("activity", "openCost", "100"), row("activity", "openCost", "200")),
                    List.of(), List.of());
            fail("同一键出现两次必须报错：后一个覆盖前一个会让同一份文件导出两次结果不同");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("同一键出现了两次"));
        }
    }

    @Test
    public void twoActiveOverridesForSameKeyIsRejected() {
        try {
            plan(List.of(row("activity", "openCost", "200")),
                    List.of(),
                    List.of(override("activity", "openCost", "180", "张三"),
                            override("activity", "openCost", "170", "李四")));
            fail("同一键两条生效覆盖必须报错：随便挑一条会让遮蔽报告给出错误结论");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("同一键有两条生效覆盖"));
        }
    }

    @Test
    public void valuesAreEscaped() {
        ParamPublishPlan plan = plan(
                List.of(row("activity", "notice", "别'删'库\\n")),
                List.of(),
                List.of());

        assertTrue("引号要按 MySQL 规则写成两个单引号：" + plan.sql(),
                plan.sql().contains("'别''删''库\\\\n'"));
    }

    @Test
    public void illegalKeyIsRejected() {
        try {
            row("activity", "openCost'; DROP TABLE config_param; --", "1");
            fail("键里出现引号或分号必须当场失败，不能让它进到会被人工 review 的脚本里");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("参数键不合法"));
        }
    }

    @Test
    public void versionMustBePositive() {
        try {
            ParamPublishPlanner.plan("dev", 0L, NOW, ZONE,
                    List.of(row("activity", "openCost", "100")), List.of(), List.of());
            fail("批次号 0 表示「从未发布」，不是合法的批次号");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("批次号必须 >= 1"));
        }
    }
}
