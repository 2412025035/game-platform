package com.zyd.game.windowbench;

import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static com.zyd.game.windowbench.Throws.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * 计划工厂的回归：选项 → 计划（含默认值与"被测对象标识"）。
 * <p>
 * 这个类过去没有任何用例，但它是三套模式共用执行层的一员（命令行与场景编排都从它构造计划），
 * 一旦默认值或键名在两处走偏，就会得到"同一份负载参数在两种入口下结果不同"这类最难查的偏差。
 * <p>
 * 另外守住 {@link PlanFactory#profileName} / {@link PlanFactory#adapterName}：
 * 这两个值会写进 {@code results.tsv} / {@code history.tsv}，是跨运行对比时唯一能说明
 * "这一行测的是什么负载"的信息。
 */
public class PlanFactoryTest {

    @Test
    public void defaultOptionsShouldProduceDocumentedDefaults() {
        BenchPlan plan = PlanFactory.from(options(), 128);
        assertEquals(128, plan.window());
        assertEquals("档位默认 NORMAL", "NORMAL", plan.profile().name());
        assertEquals("messages 默认 20000", 20_000, plan.messages());
        assertEquals("actors 默认 500", 500, plan.actors());
        assertEquals("io 默认 10ms", 10L, plan.ioMillis());
        assertEquals("cpu 默认 0us", 0L, plan.cpuMicros());
        assertEquals("mailbox 默认 2048", 2048, plan.mailboxCapacity());
        assertEquals("不指定适配器时用内置模拟负载", false, plan.usesAdapter());
    }

    @Test
    public void explicitOptionsShouldOverrideDefaults() {
        Map<String, String> options = options();
        options.put("profile", "sworn");
        options.put("actors", "2000");
        options.put("messages", "200000");
        options.put("io", "0");
        options.put("cpu", "200");
        options.put("cpuPercent", "20");
        options.put("modulePermit", "64");
        BenchPlan plan = PlanFactory.from(options, 512);

        assertEquals("档位名大小写不敏感（旧名 sworn 映射为 CRITICAL）", "CRITICAL", plan.profile().name());
        assertEquals(2000, plan.actors());
        assertEquals(200000, plan.messages());
        assertEquals(0L, plan.ioMillis());
        assertEquals(200L, plan.cpuMicros());
        assertEquals(20, plan.cpuPercent());
        assertEquals(64, plan.modulePermit());
    }

    @Test
    public void unknownProfileShouldFailWithReadableMessage() {
        Map<String, String> options = options();
        options.put("profile", "NO_SUCH_PROFILE");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> PlanFactory.from(options, 128));
        assertTrue("错误里要列出可用档位: " + e.getMessage(), e.getMessage().contains("CRITICAL"));
    }

    @Test
    public void loadIdentityShouldDistinguishAdapters() {
        // 无适配器 → 内置模拟负载：数值只反映框架与调度能力，与真实业务适配器不可比
        assertEquals("内置模拟负载", PlanFactory.adapterName(options()));

        Map<String, String> byClass = options();
        byClass.put("adapterClass", "com.zyd.game.windowbench.loads.MyActorLoad");
        assertEquals("写进表里的是类简名（避免整列都很长）", "MyActorLoad",
                PlanFactory.adapterName(byClass));

        Map<String, String> bySource = options();
        bySource.put("adapterSource", "E:\\tmp\\adapters\\MyLoad.java");
        assertEquals("源码形式取文件名去扩展名", "MyLoad", PlanFactory.adapterName(bySource));
    }

    @Test
    public void adapterShouldMakePlanReportItUsesAdapter() {
        Map<String, String> options = options();
        options.put("adapterClass", "com.example.FooLoad");
        BenchPlan plan = PlanFactory.from(options, 64);
        assertTrue("指定了 adapterClass 就该被认出来（超时默认值也因此不同）", plan.usesAdapter());
    }

    /**
     * {@code moduleGate} 的闸门模块：内置模拟负载下是驱动模块；配了适配器就必须显式给。
     * <p>
     * 这条守的是一个会产出"看起来正常的错数字"的缺陷：闸门原本固定加在驱动模块
     * {@link BenchPlan#DRIVER_MODULE} 上，而配了 {@code --adapterClass} 时真实负载走的是
     * 适配器自己声明的业务模块 —— 于是额度完全没被扫到、曲线是平的，
     * 工具却仍打印"最后那个值就是该负载需要的额度"。
     * 实测（{@code MyActorLoad}）：permits = 32 / 64 / 无 三档吞吐
     * 792,876 / 890,976 / 812,161（差异在噪声量级）。
     */
    @Test
    public void gateModuleDefaultsToDriverModuleForSyntheticLoad() {
        assertEquals("内置模拟负载确实投进驱动模块，沿用原语义",
                BenchPlan.DRIVER_MODULE, PlanFactory.gateModule(options()));
    }

    @Test
    public void gateModuleUsesExplicitTargetModuleAndTrimsIt() {
        Map<String, String> options = options();
        options.put("targetModule", "  sworn_user  ");
        assertEquals("显式指定的模块名要生效并去掉首尾空白", "sworn_user",
                PlanFactory.gateModule(options));
    }

    @Test
    public void gateModuleAcceptsAdapterWithTargetModule() {
        Map<String, String> options = options();
        options.put("adapterClass", "com.example.FooLoad");
        options.put("targetModule", "sworn_team");
        assertEquals("给了 --targetModule 就该正常受理", "sworn_team", PlanFactory.gateModule(options));
    }

    /**
     * 配了适配器却没给 {@code --targetModule} 时必须<b>直接失败</b>，而不是静默按驱动模块扫。
     * <p>
     * 断言错误信息里必须有四样东西：怎么改（选项名）、是哪个适配器、后果、替代方案 ——
     * 只说"参数不对"等于让人去猜，而猜错的方向正好是"以为闸门生效了"。
     */
    @Test
    public void gateModuleRefusesAdapterWithoutTargetModule() {
        Map<String, String> options = options();
        options.put("adapterClass", "com.zyd.game.windowbench.loads.MyActorLoad");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> PlanFactory.gateModule(options));
        String message = e.getMessage();
        assertTrue("必须给出要加的选项名: " + message, message.contains("--targetModule"));
        assertTrue("必须点名是哪个适配器: " + message, message.contains("MyActorLoad"));
        assertTrue("必须说明加错模块的后果: " + message, message.contains(BenchPlan.DRIVER_MODULE));
        assertTrue("必须给替代方案: " + message, message.contains("advise"));
    }

    private static Map<String, String> options() {
        return new HashMap<>();
    }
}
