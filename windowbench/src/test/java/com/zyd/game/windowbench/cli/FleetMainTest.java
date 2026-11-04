package com.zyd.game.windowbench.cli;

import com.zyd.game.windowbench.fleet.FleetConfig;
import com.zyd.game.windowbench.fleet.Scripts;
import com.zyd.game.windowbench.fleet.cmd.CommandScenario;
import com.zyd.game.windowbench.fleet.cmd.PlayerScriptXml;
import com.zyd.game.windowbench.fleet.script.BuiltinScripts;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 守 {@link FleetMain#playersLine(int[], int)} 的口径。
 *
 * <h2>为什么值得一条用例</h2>
 * 这一行是"这一轮压了多少玩家"的唯一来源（{@code report.txt} 的"舰队压测计划"段
 * 与 {@code meta.txt} 都取它）。它曾经在给了 {@code --sweep=100,300} 时仍打
 * {@code 玩家数 : 200}（配置默认值），于是一份报告里同时出现"200"和"[100, 300]"两个数，
 * 读的人会以为这一轮跑了 200 个玩家。留底是给人看的，数字自相矛盾比数字缺失更危险。
 *
 * <p>
 * 这类缺陷不会让任何东西报错，只会让人读错，所以只能靠用例钉住：
 * <b>有档位时输出里不能出现配置的玩家数</b>。
 */
public class FleetMainTest {

    static {
        // 注册表在 fleet、脚本实现住在 fleet.script —— 装脚本这一步是显式的，
        // 用例在调 FleetConfig.load* / Scripts.* 之前必须先装（见 BuiltinScripts）。
        BuiltinScripts.install();
    }

    /**
     * 有 {@code --sweep} 时，输出的必须是档位列表，且<b>不能</b>出现配置默认值。
     * <p>
     * 断言里刻意带上"200 不能出现"这一条：只断言"含 [100, 300]"的话，
     * 把两个数都打出来（也就是被修掉的那个写法）照样能通过。
     */
    @Test
    public void sweepTiersArePrintedInsteadOfConfiguredPlayers() {
        String line = FleetMain.playersLine(new int[]{100, 300}, 200);

        assertTrue("应打出扫描档位，实际: " + line, line.contains("[100, 300]"));
        assertTrue("应说明是逐档生效，实际: " + line, line.contains("逐档生效"));
        assertFalse("有档位时不能再打配置默认值 200，实际: " + line, line.contains("200"));
    }

    /**
     * 没有 {@code --sweep} 时仍然打配置的玩家数 —— 单档位运行下这就是事实。
     */
    @Test
    public void configuredPlayersArePrintedWhenThereIsNoSweep() {
        String line = FleetMain.playersLine(new int[0], 200);

        assertTrue("单档位运行应打配置的玩家数，实际: " + line, line.contains("200"));
        assertFalse("没有档位时不应出现档位字样，实际: " + line, line.contains("扫描档位"));
    }

    /**
     * 编排脚本（{@code --scenario}）的突发写在 XML 里，所以这一行<b>不能</b>照
     * {@code --burst} 打"无（0）"。
     * <p>
     * 守的是"报告自相矛盾"：同一份计划里上面写着"稳态步骤: … → 补发 10 条轻读 80_0"，
     * 下面写着"轻请求突发: 无（0）"，读的人不知道该信哪一条。
     * 而 {@code --burst} 对编排脚本确实不生效，所以正确做法是指明"看编排文件"。
     */
    @Test
    public void burstLinePointsAtTheScenarioInsteadOfClaimingZero() {
        CommandScenario scenario = PlayerScriptXml.parse("""
                <player-script name="fleetmain-burstline" description="突发行">
                    <steady>
                        <send cmd="80_0" expect="resultConst"/>
                        <sworn-burst times="10"/>
                    </steady>
                </player-script>
                """, null);
        Scripts.register(scenario);

        String line = FleetMain.burstLine(FleetConfig.loadDefault().withScript(scenario.name()));
        assertTrue("要指向编排文件，实际: " + line, line.contains("编排文件"));
        assertFalse("不能声称突发为 0（编排里明写着补发），实际: " + line, line.contains("无（0）"));

        // 内置脚本仍按配置值渲染，这条防止"顺手把正常路径也改坏"。
        String builtIn = FleetMain.burstLine(FleetConfig.loadDefault().withScript("sworn-read"));
        assertTrue("内置脚本没有突发时照旧打无（0），实际: " + builtIn, builtIn.contains("无（0）"));
    }
}
