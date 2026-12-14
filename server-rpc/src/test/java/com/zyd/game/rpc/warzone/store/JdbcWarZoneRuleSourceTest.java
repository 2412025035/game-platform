package com.zyd.game.rpc.warzone.store;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import javax.sql.DataSource;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.warzone.RemainderPolicy;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.warzone.publish.RuleLookup;
import com.zyd.game.misc.zone.ZoneStatus;

/**
 * <b>真实数据库上的规则来源用例</b>：{@link JdbcWarZoneRuleSource} 的三态判定与「配置错要响亮失败」。
 *
 * <p><b>为什么这组用例必须存在</b>：三态（{@code Found} / {@code NotScheduled} / {@code Missing}）
 * 是 2026-11-04 用户拍板的业务口径 —— 「不是每一期都要发版本」是合法安排。
 * 如果实现把「行不存在」和「明确不开」混成一回事，那么要么运营停开一期就告警、
 * 要么漏配一期就静默不发布，两种都只能在线上才发现。这里把两条边界各钉一条用例。
 *
 * <p><b>为什么另一半用例在测「失败」</b>：这个类的输入是<b>人填的表</b>，最容易错的不是逻辑而是数据 ——
 * {@code RuleType} 拼错、少填 {@code RemainderPolicy}、手排漏填分组。这些如果返回 {@code Missing}，
 * 就会变成「下一轮继续安静地不发布」，所以要求抛异常并带上能定位到行/列的信息。
 *
 * <p>缺省跳过（需要 {@code -Dplatform.db.properties}，见 {@link TestDatabases}）。
 */
public class JdbcWarZoneRuleSourceTest {

    private static final String PERIOD = "2026-11-03";

    private static DataSource dataSource;

    private Jdbc jdbc;

    private JdbcWarZoneRuleSource source;

    private final List<String> createdPurposes = new ArrayList<>();

    @BeforeClass
    public static void openDatabase() {
        dataSource = TestDatabases.platform();
    }

    @Before
    public void createSource() {
        jdbc = new Jdbc(dataSource);
        source = new JdbcWarZoneRuleSource(dataSource);
    }

    @After
    public void cleanUp() throws SQLException {
        for (String purpose : createdPurposes) {
            jdbc.update("DELETE FROM warzone_rule_group WHERE Purpose = ?", purpose);
            jdbc.update("DELETE FROM warzone_rule WHERE Purpose = ?", purpose);
        }
        createdPurposes.clear();
    }

    @Test
    public void missingRowShouldBeMissingNotNotScheduled() {
        String purpose = newPurpose();

        RuleLookup lookup = source.ruleFor(purpose, PERIOD);

        assertTrue("没有登记必须是 Missing（该告警），不能当成「确定不开」，实际：" + lookup,
                lookup instanceof RuleLookup.Missing);
        String reason = ((RuleLookup.Missing) lookup).reason();
        assertTrue("原因要能定位到哪一期，实际：" + reason, reason.contains(PERIOD));
        assertTrue("原因要提示怎么表达「本期不开」，实际：" + reason, reason.contains("NOT_SCHEDULED"));
    }

    @Test
    public void notScheduledRowShouldCarryTheOperatorsNote() {
        String purpose = newPurpose();
        insertRule(purpose, JdbcWarZoneRuleSource.TYPE_NOT_SCHEDULED, 3L, null, null, null, null,
                "循环时间类活动，本期不开");

        RuleLookup lookup = source.ruleFor(purpose, PERIOD);

        assertTrue("显式登记「不开」必须是 NotScheduled（不告警），实际：" + lookup,
                lookup instanceof RuleLookup.NotScheduled);
        assertEquals("运营写的理由要原样带回，否则日志里看不出为什么跳过",
                "循环时间类活动，本期不开", ((RuleLookup.NotScheduled) lookup).reason());
    }

    @Test
    public void explicitRowShouldKeepConfiguredGroupOrder() {
        String purpose = newPurpose();
        insertRule(purpose, JdbcWarZoneRuleSource.TYPE_EXPLICIT, 7L, null, null, null, null, null);
        // 组内顺序刻意与 ZoneId 升序相反：按 ZoneId 排序还原的实现会在这里露馅。
        insertGroup(purpose, 0, 0, 9);
        insertGroup(purpose, 0, 1, 5);
        insertGroup(purpose, 1, 0, 3);

        RuleLookup lookup = source.ruleFor(purpose, PERIOD);

        assertTrue("手排必须是 Found，实际：" + lookup, lookup instanceof RuleLookup.Found);
        WarZoneRule rule = ((RuleLookup.Found) lookup).rule();
        assertTrue("手排应还原成 ExplicitList，实际：" + rule.getClass(), rule instanceof WarZoneRule.ExplicitList);
        WarZoneRule.ExplicitList explicit = (WarZoneRule.ExplicitList) rule;
        assertEquals("规则版本要原样带回（进 digest）", 7L, explicit.ruleVersion());
        assertEquals("组内顺序由 Position 决定，不能按 ZoneId 重排",
                List.of(List.of(9, 5), List.of(3)), explicit.groups());
    }

    @Test
    public void explicitRowWithoutGroupsShouldFailLoudly() {
        String purpose = newPurpose();
        insertRule(purpose, JdbcWarZoneRuleSource.TYPE_EXPLICIT, 1L, null, null, null, null, null);

        IllegalStateException e = expectIllegalState(() -> source.ruleFor(purpose, PERIOD));

        assertTrue("报错要指名是哪张表没填，实际：" + e.getMessage(), e.getMessage().contains("warzone_rule_group"));
        assertTrue("报错要带上定位信息，实际：" + e.getMessage(), e.getMessage().contains(purpose));
    }

    @Test
    public void openTimeGroupedRowShouldMapEveryColumn() {
        String purpose = newPurpose();
        insertRule(purpose, JdbcWarZoneRuleSource.TYPE_OPEN_TIME_GROUPED, 2L, 4, 30,
                RemainderPolicy.DROP.name(), "OPEN,MAINTENANCE", null);

        RuleLookup lookup = source.ruleFor(purpose, PERIOD);

        assertTrue("按开服天数分组必须是 Found，实际：" + lookup, lookup instanceof RuleLookup.Found);
        WarZoneRule rule = ((RuleLookup.Found) lookup).rule();
        assertTrue("应还原成 OpenTimeGrouped，实际：" + rule.getClass(),
                rule instanceof WarZoneRule.OpenTimeGrouped);
        WarZoneRule.OpenTimeGrouped grouped = (WarZoneRule.OpenTimeGrouped) rule;
        assertEquals(2L, grouped.ruleVersion());
        assertEquals(4, grouped.groupSize());
        assertEquals(30, grouped.minOpenDays());
        assertEquals("末组策略不能有默认值，必须照表里读", RemainderPolicy.DROP, grouped.remainderPolicy());
        assertEquals(Set.of(ZoneStatus.OPEN, ZoneStatus.MAINTENANCE), grouped.includedStatuses());
    }

    @Test
    public void allowMergeUnitSplitColumnShouldReachTheRule() {
        String purpose = newPurpose();
        insertRuleWithSplit(purpose, JdbcWarZoneRuleSource.TYPE_EXPLICIT, true);
        insertGroup(purpose, 0, 0, 1);
        insertGroup(purpose, 1, 0, 2);

        RuleLookup lookup = source.ruleFor(purpose, PERIOD);

        WarZoneRule rule = ((RuleLookup.Found) lookup).rule();
        assertTrue("表里的开关要原样带回规则，实际：" + rule, rule.allowsMergeUnitSplit());

        String strictPurpose = newPurpose();
        insertRule(strictPurpose, JdbcWarZoneRuleSource.TYPE_EXPLICIT, 1L, null, null, null, null, null);
        insertGroup(strictPurpose, 0, 0, 1);
        WarZoneRule strict = ((RuleLookup.Found) source.ruleFor(strictPurpose, PERIOD)).rule();
        assertFalse("默认必须是不允许拆分", strict.allowsMergeUnitSplit());
    }

    @Test
    public void openTimeGroupedWithoutRemainderPolicyShouldFailLoudly() {
        String purpose = newPurpose();
        insertRule(purpose, JdbcWarZoneRuleSource.TYPE_OPEN_TIME_GROUPED, 1L, 4, 30, null, "OPEN", null);

        IllegalStateException e = expectIllegalState(() -> source.ruleFor(purpose, PERIOD));

        assertTrue("报错要指名是哪一列，实际：" + e.getMessage(), e.getMessage().contains("RemainderPolicy"));
    }

    @Test
    public void unknownRuleTypeShouldFailLoudly() {
        String purpose = newPurpose();
        insertRule(purpose, "WEEKLY", 1L, null, null, null, null, null);

        IllegalStateException e = expectIllegalState(() -> source.ruleFor(purpose, PERIOD));

        assertTrue("报错要回显填错的值，实际：" + e.getMessage(), e.getMessage().contains("WEEKLY"));
        assertTrue("报错要列出合法值，实际：" + e.getMessage(),
                e.getMessage().contains(JdbcWarZoneRuleSource.TYPE_NOT_SCHEDULED));
    }

    @Test
    public void unknownStatusInIncludedStatusesShouldFailLoudly() {
        String purpose = newPurpose();
        insertRule(purpose, JdbcWarZoneRuleSource.TYPE_OPEN_TIME_GROUPED, 1L, 4, 0,
                RemainderPolicy.REJECT.name(), "OPEN,BROKEN", null);

        IllegalStateException e = expectIllegalState(() -> source.ruleFor(purpose, PERIOD));

        assertTrue("报错要回显不认识的状态名，实际：" + e.getMessage(), e.getMessage().contains("BROKEN"));
    }

    /**
     * JUnit 4.12 里没有 {@code assertThrows}（4.13 才有），而父 pom 钉的就是 4.12 ——
     * 用 4.13 的 API 在 IDE 的手工 classpath 上能过、{@code mvn} 会编译失败（§五 里那条坑）。
     */
    private IllegalStateException expectIllegalState(Runnable action) {
        try {
            action.run();
        } catch (IllegalStateException expected) {
            return expected;
        }
        fail("应当抛 IllegalStateException 并带上定位信息，实际没有抛");
        return null;
    }

    private void insertRule(String purpose, String type, long ruleVersion, Integer groupSize, Integer minOpenDays,
                            String remainderPolicy, String includedStatuses, String note) {
        createdPurposes.add(purpose);
        jdbc.update("INSERT INTO warzone_rule(Purpose, PeriodKey, RuleType, RuleVersion, GroupSize, MinOpenDays, "
                        + "RemainderPolicy, IncludedStatuses, Note, UpdatedBy, UpdatedAtMs) "
                        + "VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                purpose, PERIOD, type, Long.valueOf(ruleVersion), groupSize, minOpenDays, remainderPolicy,
                includedStatuses, note, "test", Long.valueOf(1_700_000_000_000L));
    }

    private void insertRuleWithSplit(String purpose, String type, boolean allowSplit) {
        createdPurposes.add(purpose);
        jdbc.update("INSERT INTO warzone_rule(Purpose, PeriodKey, RuleType, RuleVersion, AllowMergeUnitSplit, "
                        + "UpdatedBy, UpdatedAtMs) VALUES(?, ?, ?, ?, ?, ?, ?)",
                purpose, PERIOD, type, Long.valueOf(1L), Boolean.valueOf(allowSplit), "test",
                Long.valueOf(1_700_000_000_000L));
    }

    private void insertGroup(String purpose, int groupIndex, int position, int zoneId) {
        jdbc.update("INSERT INTO warzone_rule_group(Purpose, PeriodKey, GroupIndex, Position, ZoneId) "
                + "VALUES(?, ?, ?, ?, ?)", purpose, PERIOD, Integer.valueOf(groupIndex), Integer.valueOf(position),
                Integer.valueOf(zoneId));
    }

    private String newPurpose() {
        return "rule-" + Long.toHexString(System.nanoTime());
    }
}
