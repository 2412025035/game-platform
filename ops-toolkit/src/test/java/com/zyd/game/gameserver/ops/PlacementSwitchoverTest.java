package com.zyd.game.gameserver.ops;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * {@link PlacementSwitchover.Options} 的解析口径：<b>必填项缺失/未知参数要响亮失败，
 * 默认值稳定，force/dry-run 是开关</b>。
 *
 * <p><b>为什么只测解析</b>：真正切主要连资源库；这条用例保证「命令敲错」在连库之前就报错，
 * 而不是带着 {@code unit=-1} 去查一条不存在的行。
 */
public class PlacementSwitchoverTest {

    @Test
    public void parsesRequiredAndDefaults() {
        PlacementSwitchover.Options options = PlacementSwitchover.Options.parse(
                new String[] {"--unit=70", "--target=2", "--reason=例行迁服", "--release-group=default", "--min-client-asset=b-shell-0"});

        assertEquals(70, options.unitId);
        assertEquals(2, options.targetNodeId);
        assertEquals("不写 epoch = 读当前行", -1L, options.epoch);
        assertEquals(60_000L, options.timeoutMs);
        assertEquals(1_000L, options.pollMs);
        assertFalse(options.force);
        assertFalse(options.rollback);
        assertFalse(options.dryRun);
        assertFalse(options.help);
        assertEquals("例行迁服", options.reason);
        assertTrue("默认操作者取系统用户", options.operator != null && !options.operator.isBlank());
        assertEquals("placement-audit.jsonl", options.auditFile.toString());
    }

    @Test
    public void parsesAllSwitches() {
        PlacementSwitchover.Options options = PlacementSwitchover.Options.parse(new String[] {
                "--unit=70", "--target=2", "--epoch=5", "--timeout-ms=1000", "--poll-ms=10",
                "--force", "--dry-run", "--reason=紧急", "--operator=alice", "--release-group=canary-a", "--min-client-asset=b-shell-1",
                "--audit-file=C:/logs/placement-audit.jsonl",
                "--credentials=C:/secure/resource-db.properties"});

        assertEquals(5L, options.epoch);
        assertEquals(1_000L, options.timeoutMs);
        assertEquals(10L, options.pollMs);
        assertTrue(options.force);
        assertTrue(options.dryRun);
        assertEquals("紧急", options.reason);
        assertEquals("alice", options.operator);
        assertEquals("C:\\logs\\placement-audit.jsonl", options.auditFile.toString());
        assertEquals("C:\\secure\\resource-db.properties", options.credentials.toString());
    }

    @Test
    public void reasonIsRequiredForRealWritesButOptionalForDryRun() {
        try {
            PlacementSwitchover.Options.parse(new String[] {"--unit=70", "--target=2"});
            fail("真实切主缺 --reason 必须报错");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("--reason"));
        }
        PlacementSwitchover.Options dryRun = PlacementSwitchover.Options.parse(
                new String[] {"--unit=70", "--target=2", "--dry-run", "--release-group=default", "--min-client-asset=b-shell-0"});
        assertTrue(dryRun.dryRun);
        assertEquals("", dryRun.reason);
    }

    @Test
    public void forceAndRollbackCannotBeCombined() {
        try {
            PlacementSwitchover.Options.parse(new String[] {
                    "--unit=70", "--target=2", "--reason=x", "--force", "--rollback", "--release-group=default", "--min-client-asset=b-shell-0"});
            fail("--force 与 --rollback 互斥");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("--rollback"));
        }
    }

    @Test
    public void parsesRollbackSwitch() {
        PlacementSwitchover.Options options = PlacementSwitchover.Options.parse(new String[] {
                "--unit=70", "--target=2", "--reason=回滚到旧主", "--rollback", "--release-group=default", "--min-client-asset=b-shell-0"});

        assertTrue(options.rollback);
        assertFalse(options.force);
        assertEquals("回滚到旧主", options.reason);
    }

    @Test
    public void helpDoesNotRequireUnitOrTarget() {
        PlacementSwitchover.Options options = PlacementSwitchover.Options.parse(new String[] {"--help"});

        assertTrue(options.help);
    }

    @Test
    public void missingRequiredArgumentsFailLoudly() {
        try {
            PlacementSwitchover.Options.parse(new String[] {"--target=2"});
            fail("缺 --unit 必须报错");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("--unit"));
        }
        try {
            PlacementSwitchover.Options.parse(new String[] {"--unit=70"});
            fail("缺 --target 必须报错");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("--target"));
        }
    }

    @Test
    public void unknownArgumentFailsLoudly() {
        try {
            PlacementSwitchover.Options.parse(new String[] {"--unit=70", "--target=2", "--nope"});
            fail("未知参数必须报错，不能静默忽略");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("--nope"));
        }
    }
}
