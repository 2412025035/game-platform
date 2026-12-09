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
                new String[] {"--unit=70", "--target=2"});

        assertEquals(70, options.unitId);
        assertEquals(2, options.targetNodeId);
        assertEquals("不写 epoch = 读当前行", -1L, options.epoch);
        assertEquals(60_000L, options.timeoutMs);
        assertEquals(1_000L, options.pollMs);
        assertFalse(options.force);
        assertFalse(options.dryRun);
        assertFalse(options.help);
    }

    @Test
    public void parsesAllSwitches() {
        PlacementSwitchover.Options options = PlacementSwitchover.Options.parse(new String[] {
                "--unit=70", "--target=2", "--epoch=5", "--timeout-ms=1000", "--poll-ms=10",
                "--force", "--dry-run", "--credentials=C:/secure/resource-db.properties"});

        assertEquals(5L, options.epoch);
        assertEquals(1_000L, options.timeoutMs);
        assertEquals(10L, options.pollMs);
        assertTrue(options.force);
        assertTrue(options.dryRun);
        assertEquals("C:\\secure\\resource-db.properties", options.credentials.toString());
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
