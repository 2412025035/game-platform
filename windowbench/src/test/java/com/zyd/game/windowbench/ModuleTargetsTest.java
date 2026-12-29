package com.zyd.game.windowbench;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static com.zyd.game.windowbench.Throws.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * 模块清单（{@code advise --targets=...}）的解析回归。
 * <p>
 * 这份清单决定“给哪个模块多少资源”，所以它的校验必须严格：漏掉 qps 就推不出额度、
 * 模块名重复就说不清给谁建议、窗口缺失就会让扫描用错前提 —— 这些都会静默产出一份
 * 看起来很像样但前提错误的建议，比直接报错危险得多。
 */
public class ModuleTargetsTest {

    private static final String BASE = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Modules totalQps="20000" safety="25" window="512" permits="1,4,16,0">
                %s
            </Modules>
            """;

    @Test
    public void parsesTargetsWithPerModuleAndGlobalDefaults() {
        ModuleTargets targets = parse("""
                <Module name="example_user" qps="12000" adapterClass="com.x.UserLoad"/>
                <Module name="example_team" weight="0.25" permits="1,8,0"/>
                <Module name="windowbench" qps="500"/>
                """);

        assertEquals(20_000, targets.totalQps());
        assertEquals(25, targets.safetyPercent());
        assertEquals(3, targets.targets().size());

        ModuleTargets.Target user = targets.targets().get(0);
        assertEquals("example_user", user.name());
        assertEquals("显式 qps 优先", 12_000, user.targetQps());
        assertEquals("com.x.UserLoad", user.adapterClass());
        assertEquals("继承 <Modules window>", 512, user.window());
        assertEquals("继承 <Modules permits>，0 = 不限制", 4, user.permits().length);

        ModuleTargets.Target team = targets.targets().get(1);
        assertEquals("weight × totalQps = 0.25 × 20000", 5_000, team.targetQps());
        assertNull("没给适配器 = 用内置模拟负载（演练）", team.adapterClass());
        assertEquals("单模块 permits 覆盖全局", 3, team.permits().length);
    }

    @Test
    public void moduleWindowOverridesGlobalWindow() {
        ModuleTargets targets = parse("""
                <Module name="a" qps="100" window="2048"/>
                """);
        assertEquals(2048, targets.targets().get(0).window());
    }

    @Test
    public void missingQpsAndWeightFailsFast() {
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> parse("""
                <Module name="a" adapterClass="com.x.Load"/>
                """));
        assertTrue("必须说清缺的是什么、为什么不能猜: " + error.getMessage(),
                error.getMessage().contains("qps") && error.getMessage().contains("不能猜"));
    }

    @Test
    public void duplicateModuleNameFailsFast() {
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> parse("""
                <Module name="a" qps="100"/>
                <Module name="a" qps="200"/>
                """));
        assertTrue("同名模块会让“给谁建议”有歧义: " + error.getMessage(),
                error.getMessage().contains("重复"));
    }

    @Test
    public void missingTotalQpsFailsFast() {
        String xml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <Modules safety="25" window="512">
                    <Module name="a" qps="100"/>
                </Modules>
                """;
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> ModuleTargets.parse(stream(xml)));
        assertTrue("没有目标总速率就算不出额度: " + error.getMessage(),
                error.getMessage().contains("totalQps"));
    }

    @Test
    public void emptyModuleListFailsFast() {
        assertThrows(IllegalStateException.class, () -> parse(""));
    }

    @Test
    public void wrongRootElementFailsFast() {
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> ModuleTargets.parse(
                stream("<?xml version=\"1.0\"?><Wrong><Module name=\"a\" qps=\"1\"/></Wrong>")));
        assertTrue("根节点写错时要直接说清: " + error.getMessage(), error.getMessage().contains("Modules"));
    }

    private static ModuleTargets parse(String moduleElements) {
        return ModuleTargets.parse(stream(BASE.formatted(moduleElements)));
    }

    private static ByteArrayInputStream stream(String xml) {
        return new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8));
    }
}
