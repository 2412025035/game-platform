package com.zyd.game.windowbench.fleet.cmd;

import com.zyd.game.windowbench.Throws;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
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
                    <send cmd="80_0" expect="resultConst" expectValue="1"/>
                </steady>
            </player-script>
            """;

    @Test
    public void parsesSectionsAndKeepsExecutionOrder() {
        CommandScenario scenario = PlayerScriptXml.parse("""
                <player-script name="unit-order" description="顺序">
                    <setup>
                        <sworn-create-team/>
                        <sworn-await-usable/>
                    </setup>
                    <steady>
                        <send cmd="80_0" expect="resultConst"/>
                        <send cmd="80_4" expect="resultConst"/>
                    </steady>
                </player-script>
                """, null);

        assertEquals("unit-order", scenario.name());
        assertEquals(2, scenario.setupCommands().size());
        assertEquals(2, scenario.steadyCommands().size());
        // 顺序就是执行顺序：这里断言的是"第几条是什么"，不是"包含哪些"——
        // 顺序错了压出来的东西完全不同（例如先读后建队必然全失败）。
        assertEquals(List.of("80_2"), scenario.setupCommands().get(0).commands());
        assertEquals(List.of("80_0"), scenario.setupCommands().get(1).commands());
        assertEquals(List.of("80_0"), scenario.steadyCommands().get(0).commands());
        assertEquals(List.of("80_4"), scenario.steadyCommands().get(1).commands());
        assertEquals(List.of("80_2", "80_0", "80_4"), List.copyOf(scenario.allCommands()));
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
                            <steady><sned cmd="80_0"/></steady>
                        </player-script>
                        """, null));

        String message = failure.getMessage();
        assertTrue("要指出是哪个元素: " + message, message.contains("sned"));
        // 必须列出可用项，且清单来自注册表本身：硬编码的清单一定会与实现漂移，
        // 然后把人引到一个不存在的原语上。
        assertTrue("要列出可用原语: " + message, message.contains("send"));
        assertTrue("要列出业务原语: " + message, message.contains("sworn-create-team"));
    }

    @Test
    public void unknownAttributeIsRejected() {
        IllegalArgumentException failure = Throws.assertThrows(IllegalArgumentException.class,
                () -> PlayerScriptXml.parse("""
                        <player-script name="unit-badattr">
                            <steady><send cmd="80_0" expectVal="1"/></steady>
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
                            <setup><sworn-create-team/></setup>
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
                            <steady><send cmd="80_0"/></steady>
                            <steady><send cmd="80_4"/></steady>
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
                            <steady><send cmd="80_0"/></steady>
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
                    <steady><send cmd="80_0" expect="resultConst"/></steady>
                </player-script>
                """, Path.of("some/dir/sworn-read.xml"));
        assertEquals("sworn-read", scenario.name());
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
                            <send cmd="80_0" expect="resultConst"/>
                        </repeat>
                    </steady>
                </player-script>
                """, null);
        assertEquals(List.of("80_0"), scenario.steadyCommands().get(0).commands());

        Throws.assertThrows(IllegalArgumentException.class,
                () -> PlayerScriptXml.parse("""
                        <player-script name="unit-repeat-notimes">
                            <steady><repeat><send cmd="80_0"/></repeat></steady>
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
                                <send cmd="80_2">
                                    <param name="teamName" value="Tabcdef"/>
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
                        <send cmd="80_2">
                            <param name="teamName" type="string" value="Tabcdef"/>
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
                                <send cmd="80_4">
                                    <param name="start" type="integer" value="0"/>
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
                                <send cmd="80_0" expect="resultConst" retries="5"/>
                            </steady>
                        </player-script>
                        """, null));

        // 反过来也一样：给了 retryOn 却没给 retries。
        Throws.assertThrows(IllegalArgumentException.class,
                () -> PlayerScriptXml.parse("""
                        <player-script name="unit-retry-noCount">
                            <steady>
                                <send cmd="80_0" expect="resultConst" retryOn="176012"/>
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
                                <send cmd="80_0" retryOn="176012" retries="3"/>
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
                                <send cmd="80_0" expect="resultConst" store="teamId"/>
                            </steady>
                        </player-script>
                        """, null));
        assertTrue("要写出正确格式: " + failure.getMessage(),
                failure.getMessage().contains("变量名=响应字段名"));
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
                            <steady><send cmd="80_0" expect="resultConst"/></steady>
                        </player-script>
                        """, null));
    }

    @Test
    public void shippedExampleScenarioParsesAndMirrorsTheBuiltInScript() throws Exception {
        Path file = Path.of("src", "main", "resources", "windowbench", "scenarios", "sworn-read.xml");
        assertTrue("示例编排文件必须存在（工作目录应当是模块目录）: " + file.toAbsolutePath(),
                Files.isRegularFile(file));

        CommandScenario scenario = PlayerScriptXml.load(file);
        assertEquals("sworn-read-xml", scenario.name());
        assertEquals("上场段 = 建队 + 等生效", 2, scenario.setupCommands().size());
        // 稳态 = 80_0 / 80_4 / 80_16 / 补发轻读，四条；少一条就说明示例被改坏了。
        assertEquals(4, scenario.steadyCommands().size());
        assertEquals(List.of("80_2", "80_0", "80_4", "80_16"), List.copyOf(scenario.allCommands()));
        assertNotNull(scenario.description());
        assertTrue("描述里要说清这是 XML 编排: " + scenario.description(),
                scenario.description().contains("XML 编排"));
    }

    @Test
    public void groupSizeIsParsedAndDefaultsToOne() {
        CommandScenario grouped = PlayerScriptXml.parse("""
                <player-script name="unit-group" description="分组">
                    <group size="2"/>
                    <steady><send cmd="80_0"/></steady>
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
                    <steady><send cmd="80_0"/></steady>
                </player-script>
                """, null));
        Throws.assertThrows(IllegalArgumentException.class, () -> PlayerScriptXml.parse("""
                <player-script name="unit-group-bad">
                    <group size="two"/>
                    <steady><send cmd="80_0"/></steady>
                </player-script>
                """, null));
        Throws.assertThrows(IllegalArgumentException.class, () -> PlayerScriptXml.parse("""
                <player-script name="unit-group-none">
                    <group/>
                    <steady><send cmd="80_0"/></steady>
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
                                <when role="boss"><send cmd="80_0"/></when>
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
                        <when role="leader"><send cmd="80_2"/></when>
                        <when role="member"><send cmd="80_15"/></when>
                    </setup>
                    <steady><send cmd="80_0"/></steady>
                </player-script>
                """, null);
        // 守卫内的 cmd 仍要进计划：它们确实会被发出去（由那一半玩家发）。
        assertEquals(List.of("80_2", "80_15", "80_0"), List.copyOf(scenario.allCommands()));
    }

    @Test
    public void takeRequiresAPositiveTimeout() {
        IllegalArgumentException failure = Throws.assertThrows(IllegalArgumentException.class,
                () -> PlayerScriptXml.parse("""
                        <player-script name="unit-take-no-timeout">
                            <steady><take channel="teamId" into="teamId"/></steady>
                        </player-script>
                        """, null));
        assertTrue("要说明为什么必填（不给上限会让整轮静默卡死）: " + failure.getMessage(),
                failure.getMessage().contains("timeoutMs"));

        Throws.assertThrows(IllegalArgumentException.class, () -> PlayerScriptXml.parse("""
                <player-script name="unit-take-zero-timeout">
                    <steady><take channel="teamId" into="teamId" timeoutMs="0"/></steady>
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
    public void shippedPairScenarioParsesWithGroupingAndBothRoles() throws Exception {
        Path file = Path.of("src", "main", "resources", "windowbench", "scenarios",
                "sworn-team-pair.xml");
        assertTrue("示例编排必须存在（工作目录应当是模块目录）: " + file.toAbsolutePath(),
                Files.isRegularFile(file));

        CommandScenario scenario = PlayerScriptXml.load(file);
        assertEquals("sworn-team-pair", scenario.name());
        assertEquals(2, scenario.groupSize());
        assertEquals("上场段 = 两个角色各一个 when", 2, scenario.setupCommands().size());
        assertEquals("稳态段 = 80_0 / 80_4 / 80_16", 3, scenario.steadyCommands().size());

        // 去重后的全部 cmd，按出现顺序：两个角色的命令都要在里面。
        // 顺序断言是刻意的 —— 漏掉某一半角色的命令会让"这一轮压了什么"少一半信息，
        // 而那种缺失在报告上只表现为"cmd 列表短了一点"。
        assertEquals(List.of("999_0", "999_4", "80_7", "80_0", "80_2", "80_13", "80_8",
                        "80_15", "80_4", "80_16"),
                List.copyOf(scenario.allCommands()));
        assertTrue("描述里要说清分组: " + scenario.description(),
                scenario.description().contains("每 2 人一组"));
    }
}
