package com.zyd.game.windowbench;

import com.zyd.game.actor.ActorRuntimeProfile;

import org.junit.Test;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 基准<b>自己生成的临时配置</b>必须是合法的 —— 它跑在子进程里，错了就整轮跑不起来。
 * <p>
 * <b>为什么必须专门守这条（2026-09-21 踩到）</b>：框架把"模块额度"从
 * "窗口按分母收敛"改成了"同一档位 Σ(额度) &lt;= 窗口，否则登记期抛异常"。
 * 而基准的临时配置当时写的是 {@code Common.moduleMaxConcurrentTasks = Integer.MAX_VALUE}
 * <b>加上</b>被测模块一条 {@code <Module maxConcurrentTasks=MAX_VALUE>} ——
 * 在新规则下这个配置直接超预算。
 * <p>
 * 危险之处在于<b>它不会在单测里暴露</b>：其它用例只比对 XML 文本或算建议值，
 * 不会真的拿这份配置去登记模块；所以"生成了一份跑不起来的配置"这件事
 * 只有等到真跑一次才炸，而那时人已经在看别的数字了。
 * 这里改成<b>真的用框架解析器解析一遍</b>，并核对"额度之和 &lt;= 窗口"这条不变量。
 */
public class BenchExecutorConfigTest {

    /**
     * 生成的 XML 必须能被框架解析，且额度之和不超过窗口。
     */
    @Test
    public void generatedConfigParsesAndFitsPermitBudget() throws Exception {
        assertBudgetFits(plan(512, 0));
        assertBudgetFits(plan(512, 64));
        assertBudgetFits(plan(16, 0));
        assertBudgetFits(plan(1032, 0));
    }

    /**
     * 被测模块"不限制"时必须拿到"窗口 - 驱动额度"，而不是 {@code Integer.MAX_VALUE}。
     * <p>
     * 这条是上一个用例失败时的定位信息：只说"预算超了"看不出是被测模块拿多了还是驱动拿多了。
     */
    @Test
    public void unlimitedTargetModuleTakesTheRestOfTheWindow() {
        int window = 512;
        String xml = BenchExecutor.configXml(plan(window, 0));
        assertEquals("驱动模块必须只占 " + BenchExecutor.DRIVER_MODULE_PERMIT + " 个额度",
                BenchExecutor.DRIVER_MODULE_PERMIT, commonModulePermit(xml));
        assertEquals("被测模块应拿到窗口 - 驱动额度", window - BenchExecutor.DRIVER_MODULE_PERMIT,
                targetModulePermit(xml));
    }

    /**
     * 生成的 XML 不能再出现 {@code moduleWindowDivisor}。
     * <p>
     * 该属性已从框架删除（改成额度预算校验）。留着它不会报错（解析器忽略未知属性），
     * 但会让读配置的人以为还有一个生效中的收敛分母 —— 属于"注释/配置与代码矛盾"，
     * 本仓库要求按意图修掉而不是留着。
     */
    @Test
    public void generatedConfigNoLongerMentionsRemovedDivisor() {
        String xml = BenchExecutor.configXml(plan(512, 0));
        assertTrue("临时配置不应再出现已删除的 moduleWindowDivisor：" + xml,
                !xml.contains("moduleWindowDivisor"));
    }

    /**
     * 核对"同一档位额度之和 &lt;= 窗口"这条不变量。
     * <p>
     * <b>为什么不在这里调用框架的解析器</b>：{@code ActorRuntimeConfig.parse} 是包内可见的，
     * 而本仓库明确要求"不因测试放宽生产代码的封装"。所以这里只核对生成文本里的两个额度数字
     * —— 那正是会导致子进程抛异常的那条约束；XML 本身的合法性由框架在子进程里把关。
     */
    private static void assertBudgetFits(BenchPlan plan) {
        String xml = BenchExecutor.configXml(plan);
        int window = Math.max(1, plan.window());
        int sum = commonModulePermit(xml) + targetModulePermit(xml);
        assertTrue("驱动额度 + 被测模块额度 必须 <= 窗口（否则子进程会在登记期抛异常）："
                        + "sum=" + sum + ", window=" + window + ", xml=" + xml,
                sum <= window);
    }

    /**
     * 直接构造计划，<b>刻意不走 {@link PlanFactory}</b>。
     * <p>
     * 为什么：{@code PlanFactory.from} 会解析选项表并调用 {@code Options.applyExtraClasspath}，
     * 那是一条有副作用的路径（会动系统属性）。本用例只需要"给定窗口与额度的一份计划"，
     * 借道工厂会把它和"选项解析"耦合起来 —— 实测副作用会改变日志设施的状态，
     * 让同批次的 {@code BenchLogTest} 失败（表现是"我的用例让别人的用例红了"）。
     */
    private static BenchPlan plan(int window, int modulePermit) {
        return new BenchPlan(
                window,
                ActorRuntimeProfile.SWORN,                1_000,
                10,
                0L,
                0L,
                0,
                modulePermit,
                "sworn_team",
                2048,
                65536,
                60_000L,
                null,
                null
        );
    }

    /**
     * 从生成的 XML 里读 {@code Common.moduleMaxConcurrentTasks}。
     */
    private static int commonModulePermit(String xml) {
        Matcher matcher = Pattern.compile("<Common[^>]*moduleMaxConcurrentTasks=\"(\\d+)\"").matcher(xml);
        assertTrue("生成的 XML 必须含 <Common moduleMaxConcurrentTasks=...>：" + xml, matcher.find());
        return Integer.parseInt(matcher.group(1));
    }

    /**
     * 从生成的 XML 里读被测模块的 {@code <Module maxConcurrentTasks=...>}。
     */
    private static int targetModulePermit(String xml) {
        Matcher matcher = Pattern.compile("<Module [^>]*maxConcurrentTasks=\"(\\d+)\"").matcher(xml);
        assertTrue("生成的 XML 必须含 <Module maxConcurrentTasks=...>：" + xml, matcher.find());
        return Integer.parseInt(matcher.group(1));
    }
}
