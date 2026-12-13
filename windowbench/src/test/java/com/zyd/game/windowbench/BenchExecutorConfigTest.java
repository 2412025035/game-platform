package com.zyd.game.windowbench;

import com.zyd.game.actor.ActorLane;
import org.junit.Test;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 基准生成的临时配置必须符合当前 lane/type schema。
 * <p>
 * 配置解析入口是 actor 的包内实现，测试桥也不随 jar 发布，所以这里不断言“解析器已接受”，
 * 而是精确检查节点/属性与数值；另用真实子进程 smoke 覆盖解析、类型登记和发压整条链。
 */
public class BenchExecutorConfigTest {

    @Test
    public void generatedConfigHasValidShapeForAllWindowAndCapCombinations() {
        for (int window : new int[]{16, 512, 1032}) {
            for (int permit : new int[]{0, 1, 64, Integer.MAX_VALUE}) {
                assertConfigShape(plan(window, permit, "sworn_team"));
            }
        }
    }

    @Test
    public void zeroPermitMeansSharedLaneAndPositivePermitWritesTypeCap() {
        String shared = BenchExecutor.configXml(plan(512, 0, "sworn_team"));
        assertFalse("0 表示不声明 Type cap：" + shared, shared.contains("<Type"));

        String capped = BenchExecutor.configXml(plan(512, 64, "sworn_team"));
        assertTrue(capped.contains("<Type name=\"sworn_team\" cap=\"64\"/>"));
        assertEquals(512, laneWindow(capped, ActorLane.CRITICAL));
    }

    @Test
    public void unboundedRequestIsClampedToWindow() {
        String capped = BenchExecutor.configXml(plan(16, Integer.MAX_VALUE, "sworn_team"));
        assertTrue(capped.contains("<Type name=\"sworn_team\" cap=\"16\"/>"));
    }

    @Test
    public void generatedConfigContainsNoRemovedKeysOrNodes() {
        String xml = BenchExecutor.configXml(plan(512, 64, "sworn_team"));
        assertFalse(xml, xml.contains("moduleMaxConcurrentTasks"));
        assertFalse(xml, xml.contains("maxConcurrentTasks="));
        assertFalse(xml, xml.contains("<Global"));
        assertFalse(xml, xml.contains("<Sworn"));
        assertFalse(xml, xml.contains("<Module"));
        assertFalse(xml, xml.contains("minWindowFactor"));
        assertFalse(xml, xml.contains("recycleTrigger"));
    }

    @Test
    public void everyRegisteredLaneHasExactlyOneWindowSource() {
        String xml = BenchExecutor.configXml(plan(128, 0, "sworn_team"));
        for (ActorLane lane : ActorLane.registered()) {
            Matcher matcher = Pattern.compile("<Lane name=\"" + lane.name() + "\"([^>]*)/>")
                    .matcher(xml);
            assertTrue("缺少 lane " + lane + ": " + xml, matcher.find());
            String attributes = matcher.group(1);
            boolean window = attributes.contains("window=\"");
            boolean factor = attributes.contains("windowFactor=\"");
            assertTrue("window 与 windowFactor 必须恰好一个: " + attributes, window ^ factor);
        }
    }

    @Test(timeout = 90_000L)
    public void unboundedSyntheticRunStartsInChildProcessAndCompletes() {
        BenchPlan plan = smokePlan(0);
        BenchResult result = BenchExecutor.run(plan);
        assertFalse("子进程未完成全部消息: " + result.statsSummary(), result.incomplete());
        assertEquals(plan.messages(), result.completed());
    }

    @Test(timeout = 90_000L)
    public void boundedSyntheticRunAppliesTypeCapAndCompletes() {
        BenchPlan plan = smokePlan(8);
        BenchResult result = BenchExecutor.run(plan);
        assertFalse("子进程未完成全部消息: " + result.statsSummary(), result.incomplete());
        assertEquals(plan.messages(), result.completed());
        assertTrue("结果应带实际 Type cap 快照: " + result.statsSummary(),
                result.targetModulePermitSummary().contains("cap=8"));
    }

    private static BenchPlan smokePlan(int permit) {
        return new BenchPlan(
                64,
                ActorLane.CRITICAL,
                200,
                4,
                0L,
                0L,
                0,
                permit,
                BenchPlan.DRIVER_MODULE,
                256,
                4096,
                60_000L,
                null,
                null
        );
    }

    private static void assertConfigShape(BenchPlan plan) {
        String xml = BenchExecutor.configXml(plan);
        int expectedWindow = Math.max(1, plan.window());
        assertEquals(expectedWindow, laneWindow(xml, plan.profile()));
        if (plan.modulePermit() > 0) {
            int expectedCap = Math.min(plan.modulePermit(), expectedWindow);
            assertTrue(xml.contains("<Type name=\"" + plan.effectiveTargetModule()
                    + "\" cap=\"" + expectedCap + "\"/>"));
        } else {
            assertFalse(xml.contains("<Type"));
        }
    }

    private static int laneWindow(String xml, ActorLane lane) {
        Matcher matcher = Pattern.compile(
                "<Lane name=\"" + lane.name() + "\" window=\"(\\d+)\"").matcher(xml);
        assertTrue(xml, matcher.find());
        return Integer.parseInt(matcher.group(1));
    }

    private static BenchPlan plan(int window, int modulePermit, String targetType) {
        return new BenchPlan(
                window,
                ActorLane.CRITICAL,
                1_000,
                10,
                0L,
                0L,
                0,
                modulePermit,
                targetType,
                2048,
                65536,
                60_000L,
                null,
                null
        );
    }
}
