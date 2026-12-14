package com.zyd.game.misc.warzone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

import com.zyd.game.misc.Fixtures;
import com.zyd.game.misc.zone.ZoneDefinition;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.misc.zone.ZoneStatus;

/**
 * 划分计算的验收（任务书 §8.5 的 W01/W02 项）：确定性、合服归一、重复/遗漏、
 * 开服条件、末组不足、基准时间。
 *
 * <p>所有时间都是显式常量，没有一处 {@code Thread.sleep} 或读取墙上时钟 ——
 * 时间相关用例若靠「等到某一秒」通过，那它在慢机器上就会假失败，在快机器上会假通过。
 */
public class WarZonePartitionCalculatorTest {

    private static final long T0 = 1_000L * Fixtures.DAY;

    private static ZoneDirectorySnapshot simpleDirectory() {
        return Fixtures.directory(3L, T0,
                Fixtures.zone(1, T0, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, T0 + Fixtures.DAY, ZoneStatus.OPEN, 2),
                Fixtures.zone(3, T0 + 2 * Fixtures.DAY, ZoneStatus.OPEN, 3));
    }

    // ------------------------------------------------------------------ 确定性

    @Test
    public void sameInputShouldProduceSameDigestAndSameGroups() {
        ZoneDirectorySnapshot directory = simpleDirectory();
        WarZoneRule rule = Fixtures.explicit("ranking", "2026-11-03", 5L,
                List.of(List.of(1, 2), List.of(3)));
        PartitionPlan first = WarZonePartitionCalculator.plan(rule, directory, T0 + 10 * Fixtures.DAY);
        PartitionPlan second = WarZonePartitionCalculator.plan(rule, directory, T0 + 10 * Fixtures.DAY);
        assertEquals(first.digest(), second.digest());
        assertEquals(first.groups(), second.groups());
    }

    @Test
    public void directoryInputOrderShouldNotChangeResult() {
        List<ZoneDefinition> forward = Arrays.asList(
                Fixtures.zone(1, T0, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, T0 + Fixtures.DAY, ZoneStatus.OPEN, 2),
                Fixtures.zone(3, T0 + 2 * Fixtures.DAY, ZoneStatus.OPEN, 3));
        List<ZoneDefinition> backward = new ArrayList<>(forward);
        java.util.Collections.reverse(backward);

        ZoneDirectorySnapshot a = Fixtures.directory(3L, T0, forward.toArray(new ZoneDefinition[0]));
        ZoneDirectorySnapshot b = Fixtures.directory(3L, T0, backward.toArray(new ZoneDefinition[0]));
        WarZoneRule rule = Fixtures.grouped("ranking", "2026-11-03", 5L, 2, 0, RemainderPolicy.DROP);

        PartitionPlan pa = WarZonePartitionCalculator.plan(rule, a, T0 + 10 * Fixtures.DAY);
        PartitionPlan pb = WarZonePartitionCalculator.plan(rule, b, T0 + 10 * Fixtures.DAY);
        assertEquals("目录入参顺序不能改变摘要", pa.digest(), pb.digest());
        assertEquals(pa.groups(), pb.groups());
    }

    @Test
    public void groupIndexShouldStartAtZeroAndBeSequential() {
        ZoneDirectorySnapshot directory = Fixtures.directory(3L, T0,
                Fixtures.zone(1, T0, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, T0 + Fixtures.DAY, ZoneStatus.OPEN, 2),
                Fixtures.zone(3, T0 + 2 * Fixtures.DAY, ZoneStatus.OPEN, 3),
                Fixtures.zone(4, T0 + 3 * Fixtures.DAY, ZoneStatus.OPEN, 4));
        PartitionPlan plan = WarZonePartitionCalculator.plan(
                Fixtures.grouped("ranking", "p", 1L, 2, 0, RemainderPolicy.REJECT), directory,
                T0 + 10 * Fixtures.DAY);
        assertEquals(2, plan.groups().size());
        assertEquals(0, plan.groups().get(0).groupIndex());
        assertEquals(1, plan.groups().get(1).groupIndex());
    }

    // ------------------------------------------------------------------ 合服归一

    @Test
    public void mergedZoneShouldStayInOneWarZone() {
        // zoneId 11 与 12 是同一合服单元（resourceId=7）：必须同组，且 resourceIds 只出现一次。
        ZoneDirectorySnapshot directory = Fixtures.directory(1L, T0,
                Fixtures.zone(11, T0, ZoneStatus.OPEN, 7),
                Fixtures.zone(12, T0 + Fixtures.DAY, ZoneStatus.OPEN, 7),
                Fixtures.zone(21, T0 + 2 * Fixtures.DAY, ZoneStatus.OPEN, 8));
        PartitionPlan plan = WarZonePartitionCalculator.plan(
                Fixtures.grouped("ranking", "p", 1L, 2, 0, RemainderPolicy.DROP), directory, T0 + 10 * Fixtures.DAY);
        assertEquals(1, plan.groups().size());
        ZoneAssignment only = plan.groups().get(0);
        assertEquals(List.of(11, 12, 21), only.zoneIds());
        assertEquals(List.of(7, 8), only.resourceIds());
    }

    @Test
    public void mergeUnitShouldBeSortedByEarliestOpenTime() {
        // 单元 7 的最早开服时间是 T0（zoneId 12 更晚），因此它排在单元 8 之前。
        ZoneDirectorySnapshot directory = Fixtures.directory(1L, T0,
                Fixtures.zone(12, T0 + 5 * Fixtures.DAY, ZoneStatus.OPEN, 7),
                Fixtures.zone(11, T0, ZoneStatus.OPEN, 7),
                Fixtures.zone(21, T0 + 2 * Fixtures.DAY, ZoneStatus.OPEN, 8));
        PartitionPlan plan = WarZonePartitionCalculator.plan(
                Fixtures.grouped("ranking", "p", 1L, 1, 0, RemainderPolicy.DROP), directory, T0 + 10 * Fixtures.DAY);
        assertEquals(2, plan.groups().size());
        assertEquals(List.of(11, 12), plan.groups().get(0).zoneIds());
        assertEquals(List.of(21), plan.groups().get(1).zoneIds());
    }

    // ------------------------------------------------------------------ 显式名单的校验

    @Test
    public void explicitUnknownZoneShouldBeReported() {
        try {
            WarZonePartitionCalculator.plan(Fixtures.explicit("ranking", "p", 1L, List.of(List.of(1, 99))),
                    simpleDirectory(), T0 + 10 * Fixtures.DAY);
            fail("未知 zoneId 必须拒绝");
        } catch (WarZoneRuleException expected) {
            assertTrue(expected.has(ValidationCode.UNKNOWN_ZONE));
            assertTrue("消息要指名 zoneId 与目录版本，实际：" + expected.getMessage(),
                    expected.getMessage().contains("zoneId=99") && expected.getMessage().contains("版本 3"));
        }
    }

    @Test
    public void explicitDuplicateAssignmentShouldBeReported() {
        try {
            WarZonePartitionCalculator.plan(Fixtures.explicit("ranking", "p", 1L, List.of(List.of(1, 2), List.of(2, 3))),
                    simpleDirectory(), T0 + 10 * Fixtures.DAY);
            fail("同一 zoneId 出现在两组必须拒绝");
        } catch (WarZoneRuleException expected) {
            assertTrue(expected.has(ValidationCode.DUPLICATE_ASSIGNMENT));
            assertTrue("消息要指名 zoneId 与两个组号，实际：" + expected.getMessage(),
                    expected.getMessage().contains("zoneId=2")
                            && expected.getMessage().contains("第 0 组")
                            && expected.getMessage().contains("第 1 组"));
        }
    }

    @Test
    public void explicitMissingOpenZoneShouldBeReported() {
        try {
            WarZonePartitionCalculator.plan(Fixtures.explicit("ranking", "p", 1L, List.of(List.of(1, 2))),
                    simpleDirectory(), T0 + 10 * Fixtures.DAY);
            fail("OPEN 的服没有被任何组收走必须拒绝（否则活动开始时该服没有归属）");
        } catch (WarZoneRuleException expected) {
            assertTrue(expected.has(ValidationCode.MISSING_ZONE));
            assertTrue("消息要指名 zoneId，实际：" + expected.getMessage(),
                    expected.getMessage().contains("zoneId=3"));
        }
    }

    @Test
    public void explicitClosedZoneShouldBeExcludedNotReported() {
        ZoneDirectorySnapshot directory = Fixtures.directory(1L, T0,
                Fixtures.zone(1, T0, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, T0, ZoneStatus.CLOSED, 2));
        PartitionPlan plan = WarZonePartitionCalculator.plan(
                Fixtures.explicit("ranking", "p", 1L, List.of(List.of(1))), directory, T0 + 10 * Fixtures.DAY);
        assertEquals(1, plan.groups().size());
        assertEquals(1, plan.exclusions().size());
        assertEquals(2, plan.exclusions().get(0).zoneId());
        assertTrue("排除原因要能解释清楚，实际：" + plan.exclusions().get(0).reason(),
                plan.exclusions().get(0).reason().contains("CLOSED"));
    }

    @Test
    public void explicitMergeUnitSplitShouldBeReported() {
        ZoneDirectorySnapshot directory = Fixtures.directory(1L, T0,
                Fixtures.zone(11, T0, ZoneStatus.OPEN, 7),
                Fixtures.zone(12, T0, ZoneStatus.OPEN, 7));
        try {
            WarZonePartitionCalculator.plan(
                    Fixtures.explicit("ranking", "p", 1L, List.of(List.of(11), List.of(12))), directory,
                    T0 + 10 * Fixtures.DAY);
            fail("拆合服单元必须拒绝（否则两个战区同时写同一份数据）");
        } catch (WarZoneRuleException expected) {
            assertTrue(expected.has(ValidationCode.MERGE_UNIT_SPLIT));
            assertTrue("消息要指名单元与两个 zoneId，实际：" + expected.getMessage(),
                    expected.getMessage().contains("resourceId=7")
                            && expected.getMessage().contains("zoneId=11")
                            && expected.getMessage().contains("zoneId=12"));
        }
    }

    @Test
    public void explicitMergeUnitSplitShouldBeAllowedOnlyWhenRuleSaysSo() {
        ZoneDirectorySnapshot directory = Fixtures.directory(1L, T0,
                Fixtures.zone(11, T0, ZoneStatus.OPEN, 7),
                Fixtures.zone(12, T0, ZoneStatus.OPEN, 7));
        try {
            WarZonePartitionCalculator.plan(
                    Fixtures.explicit("ranking", "p", 1L, List.of(List.of(11), List.of(12))), directory,
                    T0 + 10 * Fixtures.DAY);
            fail("默认必须拒绝");
        } catch (WarZoneRuleException expected) {
            assertTrue(expected.has(ValidationCode.MERGE_UNIT_SPLIT));
        }

        WarZoneRule permissive = new WarZoneRule.ExplicitList("ranking", "p", 1L, true,
                List.of(List.of(11), List.of(12)));
        PartitionPlan plan = WarZonePartitionCalculator.plan(permissive, directory, T0 + 10 * Fixtures.DAY);
        assertEquals(2, plan.groups().size());
        assertEquals(List.of(11), plan.groups().get(0).zoneIds());
        assertEquals(List.of(12), plan.groups().get(1).zoneIds());
    }

    @Test
    public void explicitIsolationMixShouldBeReported() {
        ZoneDirectorySnapshot directory = Fixtures.directory(1L, T0,
                Fixtures.zoneIn(1, T0, ZoneStatus.OPEN, 1, "cn"),
                Fixtures.zoneIn(2, T0, ZoneStatus.OPEN, 2, "us"));
        try {
            WarZonePartitionCalculator.plan(
                    Fixtures.explicit("ranking", "p", 1L, List.of(List.of(1, 2))), directory, T0 + 10 * Fixtures.DAY);
            fail("同一组混不同隔离域必须拒绝");
        } catch (WarZoneRuleException expected) {
            assertTrue(expected.has(ValidationCode.ISOLATION_VIOLATION));
            assertTrue("消息要指名两个隔离域，实际：" + expected.getMessage(),
                    expected.getMessage().contains("cn") && expected.getMessage().contains("us"));
        }
    }

    @Test
    public void explicitEmptyGroupShouldBeReported() {
        try {
            WarZonePartitionCalculator.plan(
                    Fixtures.explicit("ranking", "p", 1L, List.of(List.of(1, 2, 3), List.of())),
                    simpleDirectory(), T0 + 10 * Fixtures.DAY);
            fail("空组必须拒绝");
        } catch (WarZoneRuleException expected) {
            assertTrue(expected.has(ValidationCode.EMPTY_GROUP));
        }
    }

    @Test
    public void multipleViolationsShouldBeReportedTogether() {
        // 一次报全，避免管理员「改一个错、再跑一次、又冒出一个」的循环。
        try {
            WarZonePartitionCalculator.plan(Fixtures.explicit("ranking", "p", 1L, List.of(List.of(1, 98), List.of(2, 99))),
                    simpleDirectory(), T0 + 10 * Fixtures.DAY);
            fail("必须抛异常");
        } catch (WarZoneRuleException expected) {
            long unknown = expected.violations().stream()
                    .filter(v -> v.code() == ValidationCode.UNKNOWN_ZONE).count();
            assertEquals("两个未知服要各报一条", 2L, unknown);
            assertTrue(expected.has(ValidationCode.MISSING_ZONE));
        }
    }

    // ------------------------------------------------------------------ 开服时间分组的筛选

    @Test
    public void zoneBelowMinOpenDaysShouldBeExcludedByBasisTime() {
        ZoneDirectorySnapshot directory = Fixtures.directory(1L, T0,
                Fixtures.zone(1, T0, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, T0 + 5 * Fixtures.DAY, ZoneStatus.OPEN, 2));
        PartitionPlan plan = WarZonePartitionCalculator.plan(
                Fixtures.grouped("ranking", "p", 1L, 1, 3, RemainderPolicy.DROP), directory, T0 + 4 * Fixtures.DAY);
        assertEquals(1, plan.groups().size());
        assertEquals(List.of(1), plan.groups().get(0).zoneIds());
        assertEquals(1, plan.exclusions().size());
        assertEquals(2, plan.exclusions().get(0).zoneId());
    }

    @Test
    public void basisTimeMustNotPrecedeDirectoryCreation() {
        ZoneDirectorySnapshot directory = Fixtures.directory(4L, T0, Fixtures.zone(1, T0, ZoneStatus.OPEN, 1));
        try {
            WarZonePartitionCalculator.plan(
                    Fixtures.grouped("ranking", "p", 1L, 1, 0, RemainderPolicy.DROP), directory, T0 - 1);
            fail("基准时间早于目录生成时间必须拒绝（否则「按未来目录算过去的活动」）");
        } catch (WarZoneRuleException expected) {
            assertTrue(expected.has(ValidationCode.BASIS_TIME_INVALID));
            assertTrue("消息要带目录版本与两个时间，实际：" + expected.getMessage(),
                    expected.getMessage().contains("版本 4") && expected.getMessage().contains("createdAtMs="));
        }
    }

    @Test
    public void closedUnitShouldBeExcludedInGroupedStrategy() {
        ZoneDirectorySnapshot directory = Fixtures.directory(1L, T0,
                Fixtures.zone(1, T0, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, T0, ZoneStatus.CLOSED, 2));
        PartitionPlan plan = WarZonePartitionCalculator.plan(
                Fixtures.grouped("ranking", "p", 1L, 1, 0, RemainderPolicy.DROP), directory, T0 + 10 * Fixtures.DAY);
        assertEquals(1, plan.groups().size());
        assertEquals(1, plan.exclusions().size());
        assertTrue(plan.exclusions().get(0).reason().contains("CLOSED"));
    }

    // ------------------------------------------------------------------ 末组不足

    @Test
    public void openTimeGroupedIsolationMixShouldBeReported() {
        // 与显式名单同一条判据：同一组混了不同隔离域就拒绝。
        // 自动分组尤其容易撞上它：两个地域的服开服时间相近，会自然被切进同一组。
        ZoneDirectorySnapshot directory = Fixtures.directory(1L, T0,
                Fixtures.zoneIn(1, T0, ZoneStatus.OPEN, 1, "cn"),
                Fixtures.zoneIn(2, T0, ZoneStatus.OPEN, 2, "us"));
        try {
            WarZonePartitionCalculator.plan(
                    Fixtures.grouped("ranking", "p", 1L, 2, 0, RemainderPolicy.REJECT), directory,
                    T0 + 10 * Fixtures.DAY);
            fail("自动分组把不同隔离域切进同一组必须拒绝");
        } catch (WarZoneRuleException expected) {
            assertTrue(expected.has(ValidationCode.ISOLATION_VIOLATION));
            assertTrue("消息要指名组号、两个隔离域与 zoneId，实际：" + expected.getMessage(),
                    expected.getMessage().contains("第 0 组")
                            && expected.getMessage().contains("cn")
                            && expected.getMessage().contains("us")
                            && expected.getMessage().contains("zoneId="));
        }
    }

    @Test
    public void openTimeGroupedSameIsolationShouldPass() {
        ZoneDirectorySnapshot directory = Fixtures.directory(1L, T0,
                Fixtures.zoneIn(1, T0, ZoneStatus.OPEN, 1, "cn"),
                Fixtures.zoneIn(2, T0, ZoneStatus.OPEN, 2, "cn"));
        PartitionPlan plan = WarZonePartitionCalculator.plan(
                Fixtures.grouped("ranking", "p", 1L, 2, 0, RemainderPolicy.REJECT), directory,
                T0 + 10 * Fixtures.DAY);
        assertEquals(1, plan.groups().size());
        assertEquals(List.of(1, 2), plan.groups().get(0).zoneIds());
    }

    @Test
    public void remainderShouldBeRejectedByDefault() {
        ZoneDirectorySnapshot directory = Fixtures.directory(1L, T0,
                Fixtures.zone(1, T0, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, T0 + Fixtures.DAY, ZoneStatus.OPEN, 2),
                Fixtures.zone(3, T0 + 2 * Fixtures.DAY, ZoneStatus.OPEN, 3));
        try {
            WarZonePartitionCalculator.plan(
                    Fixtures.grouped("ranking", "p", 1L, 2, 0, RemainderPolicy.REJECT), directory,
                    T0 + 10 * Fixtures.DAY);
            fail("末组不足且处置为 REJECT 时必须拒绝");
        } catch (WarZoneRuleException expected) {
            assertTrue(expected.has(ValidationCode.GROUP_SIZE_MISMATCH));
            assertTrue("消息要说清末组实际数量与配置，实际：" + expected.getMessage(),
                    expected.getMessage().contains("末组只有 1") && expected.getMessage().contains("groupSize=2"));
        }
    }

    @Test
    public void remainderShouldBeDroppedWithExplicitReason() {
        ZoneDirectorySnapshot directory = Fixtures.directory(1L, T0,
                Fixtures.zone(1, T0, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, T0 + Fixtures.DAY, ZoneStatus.OPEN, 2),
                Fixtures.zone(3, T0 + 2 * Fixtures.DAY, ZoneStatus.OPEN, 3));
        PartitionPlan plan = WarZonePartitionCalculator.plan(
                Fixtures.grouped("ranking", "p", 1L, 2, 0, RemainderPolicy.DROP), directory, T0 + 10 * Fixtures.DAY);
        assertEquals(1, plan.groups().size());
        assertEquals(List.of(1, 2), plan.groups().get(0).zoneIds());
        assertEquals(1, plan.exclusions().size());
        assertEquals(3, plan.exclusions().get(0).zoneId());
        assertTrue("丢弃必须写明原因，实际：" + plan.exclusions().get(0).reason(),
                plan.exclusions().get(0).reason().contains("DROP"));
    }

    @Test
    public void remainderShouldBeKeptAsSmallerLastGroupWhenAccepted() {
        ZoneDirectorySnapshot directory = Fixtures.directory(1L, T0,
                Fixtures.zone(1, T0, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, T0 + Fixtures.DAY, ZoneStatus.OPEN, 2),
                Fixtures.zone(3, T0 + 2 * Fixtures.DAY, ZoneStatus.OPEN, 3));
        PartitionPlan plan = WarZonePartitionCalculator.plan(
                Fixtures.grouped("ranking", "p", 1L, 2, 0, RemainderPolicy.ACCEPT), directory, T0 + 10 * Fixtures.DAY);
        assertEquals("ACCEPT 不丢服：末组照常成为一组", 2, plan.groups().size());
        assertEquals(List.of(1, 2), plan.groups().get(0).zoneIds());
        assertEquals("末组可以比其他组小", List.of(3), plan.groups().get(1).zoneIds());
        assertTrue("ACCEPT 不产生排除项", plan.exclusions().isEmpty());
    }

    @Test
    public void tieOnOpenTimeShouldBreakByZoneId() {
        ZoneDirectorySnapshot directory = Fixtures.directory(1L, T0,
                Fixtures.zone(9, T0, ZoneStatus.OPEN, 9),
                Fixtures.zone(4, T0, ZoneStatus.OPEN, 4),
                Fixtures.zone(7, T0, ZoneStatus.OPEN, 7));
        PartitionPlan plan = WarZonePartitionCalculator.plan(
                Fixtures.grouped("ranking", "p", 1L, 3, 0, RemainderPolicy.REJECT), directory, T0 + 10 * Fixtures.DAY);
        assertEquals("开服时间并列时必须按 zoneId 兜底，否则两个进程会给出不同分组",
                List.of(4, 7, 9), plan.groups().get(0).zoneIds());
    }

    // ------------------------------------------------------------------ 多用途

    @Test
    public void differentPurposesMayPartitionDifferently() {
        ZoneDirectorySnapshot directory = simpleDirectory();
        long basis = T0 + 10 * Fixtures.DAY;
        PartitionPlan ranking = WarZonePartitionCalculator.plan(
                Fixtures.explicit("ranking", "p", 1L, List.of(List.of(1, 2), List.of(3))), directory, basis);
        PartitionPlan cross = WarZonePartitionCalculator.plan(
                Fixtures.explicit("cross_event", "p", 1L, List.of(List.of(1), List.of(2, 3))), directory, basis);
        assertFalse(ranking.digest().equals(cross.digest()));
        assertEquals(List.of(1, 2, 3), ranking.assignedZoneIds());
        assertEquals(List.of(1, 2, 3), cross.assignedZoneIds());
    }

    @Test
    public void exclusionsShouldBeSortedByZoneId() {
        ZoneDirectorySnapshot directory = Fixtures.directory(1L, T0,
                Fixtures.zone(5, T0, ZoneStatus.CLOSED, 5),
                Fixtures.zone(1, T0, ZoneStatus.OPEN, 1),
                Fixtures.zone(3, T0, ZoneStatus.MAINTENANCE, 3));
        PartitionPlan plan = WarZonePartitionCalculator.plan(
                Fixtures.explicit("ranking", "p", 1L, List.of(List.of(1))), directory, T0 + 10 * Fixtures.DAY);
        assertEquals(List.of(3, 5), List.of(plan.exclusions().get(0).zoneId(), plan.exclusions().get(1).zoneId()));
    }
}