package com.zyd.game.windowbench.fleet.cmd;

import com.zyd.game.windowbench.Throws;
import org.junit.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 守 {@link PlayerScriptXml} 的加载期校验。
 *
 * <h2>为什么这些用例值得单独写</h2>
 * 编排层是"不写代码就能改压什么"的入口，所以它<b>写错的方式</b>比它"写对的方式"更重要：
 * 一个拼错的元素名或属性名如果被静默忽略，那一轮压测照样跑完、报告照样漂亮，
 * 只是压的东西不是作者想要的 —— 这类问题在结果里完全看不出来。
 * 因此下面每条用例对应一种"静默失真"的可能，而不是对应一段正常路径。
 */
public class PlayerScriptXmlTest {

    private static final String MINIMAL = """
            <?xml version="1.0" encoding="UTF-8"?>
            <player-script name="unit-minimal" description="最小可用编排">
                <steady>
                    <send cmd="0_3" expect="resultConst" expectValue="1"/>
                </steady>
            </player-script>
            """;

    @Test
    public void parsesSectionsAndKeepsExecutionOrder() {
        CommandScenario scenario = PlayerScriptXml.parse("""
                <player-script name="unit-order" description="顺序">
                    <setup>
                        <send cmd="0_0" expect="resultConst"/>
                        <send cmd="0_2" expect="resultConst"/>
                    </setup>
                    <steady>
                        <send cmd="0_3" expect="resultConst"/>
                        <send cmd="0_4" expect="resultConst"/>
                    </steady>
                </player-script>
                """, null);

        assertEquals("unit-order", scenario.name());
        assertEquals(2, scenario.setupCommands().size());
        assertEquals(2, scenario.steadyCommands().size());
        // 顺序就是执行顺序：这里断言的是"第几条是什么"，不是"包含哪些"——
        // 顺序错了压出来的东西完全不同。
        assertEquals(List.of("0_0"), scenario.setupCommands().get(0).commands());
        assertEquals(List.of("0_2"), scenario.setupCommands().get(1).commands());
        assertEquals(List.of("0_3"), scenario.steadyCommands().get(0).commands());
        assertEquals(List.of("0_4"), scenario.steadyCommands().get(1).commands());
        assertEquals(List.of("0_0", "0_2", "0_3", "0_4"), List.copyOf(scenario.allCommands()));
    }

    @Test
    public void setupIsOptional() {
        CommandScenario scenario = PlayerScriptXml.parse(MINIMAL, null);
        assertTrue("没有 <setup> 时上场段应为空", scenario.setupCommands().isEmpty());
        assertEquals(1, scenario.steadyCommands().size());
    }

    @Test
    public void unknownElementListsAvailablePrimitives() {
        IllegalArgumentException failure = Throws.assertThrows(IllegalArgumentException.class,
                () -> PlayerScriptXml.parse("""
                        <player-script name="unit-unknown">
                            <steady><sned cmd="0_3"/></steady>
                        </player-script>
                        """, null));

        String message = failure.getMessage();
        assertTrue("要指出是哪个元素: " + message, message.contains("sned"));
        // 必须列出可用项，且清单来自注册表本身：硬编码的清单一定会与实现漂移，
        // 然后把人引到一个不存在的原语上。
        assertTrue("要列出可用原语: " + message, message.contains("send"));
        assertTrue("要列出组合原语: " + message, message.contains("repeat"));
        assertTrue("要列出会合原语: " + message, message.contains("take"));
    }

    @Test
    public void unknownAttributeIsRejected() {
        IllegalArgumentException failure = Throws.assertThrows(IllegalArgumentException.class,
                () -> PlayerScriptXml.parse("""
                        <player-script name="unit-badattr">
                            <steady><send cmd="0_3" expectVal="1"/></steady>
                        </player-script>
                        """, null));

        String message = failure.getMessage();
        assertTrue("要点出写错的属性: " + message, message.contains("expectVal"));
        assertTrue("要列出可用属性: " + message, message.contains("expectValue"));
    }

    @Test
    public void missingSteadyIsRejected() {
        IllegalArgumentException failure = Throws.assertThrows(IllegalArgumentException.class,
                () -> PlayerScriptXml.parse("""
                        <player-script name="unit-nosteady">
                            <setup><send cmd="0_3"/></setup>
                        </player-script>
                        """, null));
        assertTrue("要说明缺的是 steady 段: " + failure.getMessage(),
                failure.getMessage().contains("steady"));
    }

    @Test
    public void emptySteadyIsRejected() {
        Throws.assertThrows(IllegalArgumentException.class,
                () -> PlayerScriptXml.parse("""
                        <player-script name="unit-emptysteady">
                            <steady></steady>
                        </player-script>
                        """, null));
    }

    @Test
    public void duplicatedSectionIsRejected() {
        // "写两个 <steady> 时取哪一个"没有正确答案，静默取后者会让人以为改的是前一个。
        IllegalArgumentException failure = Throws.assertThrows(IllegalArgumentException.class,
                () -> PlayerScriptXml.parse("""
                        <player-script name="unit-dup">
                            <steady><send cmd="0_3"/></steady>
                            <steady><send cmd="0_2"/></steady>
                        </player-script>
                        """, null));
        assertTrue("要说明重复的是哪一段: " + failure.getMessage(),
                failure.getMessage().contains("多个"));
    }

    @Test
    public void rootAttributesAreValidated() {
        IllegalArgumentException failure = Throws.assertThrows(IllegalArgumentException.class,
                () -> PlayerScriptXml.parse("""
                        <player-script name="unit-rootattr" descrption="拼错了">
                            <steady><send cmd="0_3"/></steady>
                        </player-script>
                        """, null));
        assertTrue("要点出写错的根属性: " + failure.getMessage(),
                failure.getMessage().contains("descrption"));
    }

    @Test
    public void wrongRootTagPointsAtTheRightEntryPoint() {
        // 基准场景（<Scenario>）与玩家编排（<player-script>）是两套东西，
        // 拿错文件时要直接说清楚，而不是报一句"根节点不对"让人去猜。
        IllegalArgumentException failure = Throws.assertThrows(IllegalArgumentException.class,
                () -> PlayerScriptXml.parse("<Scenario name=\"x\"><run command=\"sweep\"/></Scenario>", null));
        assertTrue("要指出该由哪个入口加载: " + failure.getMessage(),
                failure.getMessage().contains("scenario"));
    }

    @Test
    public void nameFallsBackToFileName() {
        // 根节点不写 name 时用文件名（不含扩展名）。
        CommandScenario scenario = PlayerScriptXml.parse("""
                <player-script>
                    <steady><send cmd="0_3" expect="resultConst"/></steady>
                </player-script>
                """, Path.of("some/dir/sample-read.xml"));
        assertEquals("sample-read", scenario.name());
    }

    @Test
    public void explicitNameWins() {
        CommandScenario scenario = PlayerScriptXml.parse(MINIMAL, Path.of("some/dir/whatever.xml"));
        assertEquals("unit-minimal", scenario.name());
    }

    @Test
    public void repeatCollectsInnerCommandsAndRejectsMissingTimes() {
        CommandScenario scenario = PlayerScriptXml.parse("""
                <player-script name="unit-repeat">
                    <steady>
                        <repeat times="10">
                            <send cmd="0_3" expect="resultConst"/>
                        </repeat>
                    </steady>
                </player-script>
                """, null);
        assertEquals(List.of("0_3"), scenario.steadyCommands().get(0).commands());

        Throws.assertThrows(IllegalArgumentException.class,
                () -> PlayerScriptXml.parse("""
                        <player-script name="unit-repeat-notimes">
                            <steady><repeat><send cmd="0_3"/></repeat></steady>
                        </player-script>
                        """, null));
    }

    @Test
    public void paramTypeDefaultsToIntButRefusesSilentStringFallback() {
        // 漏写 type 又想发字符串：必须报错并告诉作者补 type="string"。
        // 静默回退成字符串会让服务端回一个看不懂的返回码，而原因在脚本里。
        IllegalArgumentException failure = Throws.assertThrows(IllegalArgumentException.class,
                () -> PlayerScriptXml.parse("""
                        <player-script name="unit-paramtype">
                            <steady>
                                <send cmd="0_2">
                                    <param name="name" value="Tabcdef"/>
                                </send>
                            </steady>
                        </player-script>
                        """, null));
        assertTrue("要告诉作者补 type: " + failure.getMessage(),
                failure.getMessage().contains("type=\"string\""));

        // 显式写 type="string" 就正常。
        CommandScenario ok = PlayerScriptXml.parse("""
                <player-script name="unit-paramtype-ok">
                    <steady>
                        <send cmd="0_2">
                            <param name="name" type="string" value="Tabcdef"/>
                        </send>
                    </steady>
                </player-script>
                """, null);
        assertEquals(1, ok.steadyCommands().size());
    }

    @Test
    public void paramRejectsUnknownType() {
        IllegalArgumentException failure = Throws.assertThrows(IllegalArgumentException.class,
                () -> PlayerScriptXml.parse("""
                        <player-script name="unit-paramtype-bad">
                            <steady>
                                <send cmd="0_3">
                                    <param name="typeId" type="integer" value="0"/>
                                </send>
                            </steady>
                        </player-script>
                        """, null));
        assertTrue("要列出可用类型: " + failure.getMessage(),
                failure.getMessage().contains("intList"));
    }

    @Test
    public void retriesWithoutRetryOnIsRejected() {
        // 给了 retries 却没给 retryOn：重试永远不会发生，属于"静默无效"的配置。
        Throws.assertThrows(IllegalArgumentException.class,
                () -> PlayerScriptXml.parse("""
                        <player-script name="unit-retry-noCode">
                            <steady>
                                <send cmd="0_3" expect="resultConst" retries="5"/>
                            </steady>
                        </player-script>
                        """, null));

        // 反过来也一样：给了 retryOn 却没给 retries。
        Throws.assertThrows(IllegalArgumentException.class,
                () -> PlayerScriptXml.parse("""
                        <player-script name="unit-retry-noCount">
                            <steady>
                                <send cmd="0_3" expect="resultConst" retryOn="409"/>
                            </steady>
                        </player-script>
                        """, null));
    }

    @Test
    public void retriesWithoutExpectIsRejected() {
        Throws.assertThrows(IllegalArgumentException.class,
                () -> PlayerScriptXml.parse("""
                        <player-script name="unit-retry-noExpect">
                            <steady>
                                <send cmd="0_3" retryOn="409" retries="3"/>
                            </steady>
                        </player-script>
                        """, null));
    }

    @Test
    public void storeSpecMustBeVariableEqualsField() {
        IllegalArgumentException failure = Throws.assertThrows(IllegalArgumentException.class,
                () -> PlayerScriptXml.parse("""
                        <player-script name="unit-store-bad">
                            <steady>
                                <send cmd="0_3" expect="resultConst" store="sharedId"/>
                            </steady>
                        </player-script>
                        """, null));
        assertTrue("要写出正确格式: " + failure.getMessage(),
                failure.getMessage().contains("变量名=响应字段名"));
    }

    @Test
    public void storeLongIsAccepted() {
        CommandScenario scenario = PlayerScriptXml.parse("""
                <player-script name="unit-store-long">
                    <steady>
                        <send cmd="0_3" expect="resultConst" storeLong="userId=userId"/>
                    </steady>
                </player-script>
                """, null);
        assertTrue(scenario.steadyCommands().get(0).describe().contains("userId"));
    }

    @Test
    public void doctypeIsRejected() {
        // XXE 防护：禁用 DOCTYPE 从根上断掉"读本地文件 / 发外部请求"。
        // 这条用例守的是 SecureXml 那一份公共策略（两套 XML 编排共用），
        // 所以它同时也是"新增入口没有绕过安全策略"的哨兵。
        Throws.assertThrows(IllegalArgumentException.class,
                () -> PlayerScriptXml.parse("""
                        <?xml version="1.0"?>
                        <!DOCTYPE player-script [<!ENTITY xxe SYSTEM "file:///c:/windows/win.ini">]>
                        <player-script name="unit-xxe">
                            <steady><send cmd="0_3" expect="resultConst"/></steady>
                        </player-script>
                        """, null));
    }

    @Test
    public void inlineScenarioDescribesSectionsAndCommands() {
        CommandScenario scenario = PlayerScriptXml.parse("""
                <player-script name="inline-sample" description="示例编排">
                    <setup><send cmd="0_0" expect="resultConst"/></setup>
                    <steady>
                        <send cmd="0_3" expect="resultConst"/>
                        <repeat times="2"><send cmd="0_2"/></repeat>
                    </steady>
                </player-script>
                """, null);
        assertEquals("inline-sample", scenario.name());
        assertEquals(1, scenario.setupCommands().size());
        assertEquals(2, scenario.steadyCommands().size());
        assertEquals(List.of("0_0", "0_3", "0_2"), List.copyOf(scenario.allCommands()));
        assertTrue("描述里要说清这是 XML 编排: " + scenario.description(),
                scenario.description().contains("XML 编排"));
        assertTrue("明细里要列出上下场步骤: " + scenario.detail(),
                scenario.detail().contains("上场步骤") && scenario.detail().contains("稳态步骤"));
    }

    @Test
    public void groupSizeIsParsedAndDefaultsToOne() {
        CommandScenario grouped = PlayerScriptXml.parse("""
                <player-script name="unit-group" description="分组">
                    <group size="2"/>
                    <steady><send cmd="0_3"/></steady>
                </player-script>
                """, null);
        assertEquals(2, grouped.groupSize());
        assertTrue("分组必须在计划里说清（否则读者不知道有几个 A/B）: " + grouped.detail(),
                grouped.detail().contains("每 2 人一组"));

        CommandScenario ungrouped = PlayerScriptXml.parse(MINIMAL, null);
        assertEquals("不写 <group> 就是每人一组、没有队友", 1, ungrouped.groupSize());
        assertFalse("不分组时不该出现分组那一行: " + ungrouped.detail(),
                ungrouped.detail().contains("分组"));
    }

    @Test
    public void groupSizeMustBeAPositiveInteger() {
        // size=0 会让组号计算除零 —— 那是运行时才炸，而编排写错的代价应该只是几秒钟。
        Throws.assertThrows(IllegalArgumentException.class, () -> PlayerScriptXml.parse("""
                <player-script name="unit-group0">
                    <group size="0"/>
                    <steady><send cmd="0_3"/></steady>
                </player-script>
                """, null));
        Throws.assertThrows(IllegalArgumentException.class, () -> PlayerScriptXml.parse("""
                <player-script name="unit-group-bad">
                    <group size="two"/>
                    <steady><send cmd="0_3"/></steady>
                </player-script>
                """, null));
        Throws.assertThrows(IllegalArgumentException.class, () -> PlayerScriptXml.parse("""
                <player-script name="unit-group-none">
                    <group/>
                    <steady><send cmd="0_3"/></steady>
                </player-script>
                """, null));
    }

    @Test
    public void whenRejectsUnknownRole() {
        // 静默不匹配的后果特别隐蔽：那一整段命令一条都不会发，而报告上只表现为
        // "请求数比预期少" —— 看起来像脚本写漏了，实际是角色名写错。
        IllegalArgumentException failure = Throws.assertThrows(IllegalArgumentException.class,
                () -> PlayerScriptXml.parse("""
                        <player-script name="unit-when-bad">
                            <steady>
                                <when role="boss"><send cmd="0_3"/></when>
                            </steady>
                        </player-script>
                        """, null));
        assertTrue("要列出可用角色: " + failure.getMessage(), failure.getMessage().contains("leader"));
        assertTrue(failure.getMessage().contains("member"));
    }

    @Test
    public void whenCollectsGuardedCommandsIntoThePlan() {
        CommandScenario scenario = PlayerScriptXml.parse("""
                <player-script name="unit-when-plan">
                    <group size="2"/>
                    <setup>
                        <when role="leader"><send cmd="0_3"/></when>
                        <when role="member"><send cmd="0_2"/></when>
                    </setup>
                    <steady><send cmd="0_4"/></steady>
                </player-script>
                """, null);
        // 守卫内的 cmd 仍要进计划：它们确实会被发出去（由那一半玩家发）。
        assertEquals(List.of("0_3", "0_2", "0_4"), List.copyOf(scenario.allCommands()));
    }

    @Test
    public void takeRequiresAPositiveTimeout() {
        IllegalArgumentException failure = Throws.assertThrows(IllegalArgumentException.class,
                () -> PlayerScriptXml.parse("""
                        <player-script name="unit-take-no-timeout">
                            <steady><take channel="sharedId" into="sharedId"/></steady>
                        </player-script>
                        """, null));
        assertTrue("要说明为什么必填（不给上限会让整轮静默卡死）: " + failure.getMessage(),
                failure.getMessage().contains("timeoutMs"));

        Throws.assertThrows(IllegalArgumentException.class, () -> PlayerScriptXml.parse("""
                <player-script name="unit-take-zero-timeout">
                    <steady><take channel="sharedId" into="sharedId" timeoutMs="0"/></steady>
                </player-script>
                """, null));
    }

    @Test
    public void rendezvousPrimitivesRejectUnknownAttributes() {
        Throws.assertThrows(IllegalArgumentException.class, () -> PlayerScriptXml.parse("""
                <player-script name="unit-publish-badattr">
                    <steady><publish channel="c" value="v" timeoutMs="1"/></steady>
                </player-script>
                """, null));
    }

    @Test
    public void groupedScenarioParsesWithBothRoles() {
        CommandScenario scenario = PlayerScriptXml.parse("""
                <player-script name="grouped-sample" description="分组示例">
                    <group size="2"/>
                    <setup>
                        <when role="leader"><send cmd="0_3" expect="resultConst"/></when>
                        <when role="member">
                            <take channel="sharedId" into="sharedId" timeoutMs="500"/>
                            <send cmd="0_2" expect="resultConst"/>
                        </when>
                    </setup>
                    <steady><send cmd="0_4" expect="resultConst"/></steady>
                </player-script>
                """, null);
        assertEquals(2, scenario.groupSize());
        assertEquals("上场段 = 两个角色各一个 when", 2, scenario.setupCommands().size());
        assertEquals("稳态段 = 1 条公共命令", 1, scenario.steadyCommands().size());
        // 去重后的全部 cmd，按出现顺序：两个角色的命令都要在里面。
        assertEquals(List.of("0_3", "0_2", "0_4"), List.copyOf(scenario.allCommands()));
        assertTrue("描述里要说清分组: " + scenario.description(),
                scenario.description().contains("每 2 人一组"));
    }
}
