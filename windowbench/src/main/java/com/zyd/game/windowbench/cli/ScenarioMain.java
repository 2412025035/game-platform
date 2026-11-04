package com.zyd.game.windowbench.cli;

import com.zyd.game.windowbench.BenchLog;
import com.zyd.game.windowbench.CliFailure;
import com.zyd.game.windowbench.ConsoleEncoding;
import com.zyd.game.windowbench.Options;
import com.zyd.game.windowbench.Report;
import com.zyd.game.windowbench.scenario.Scenario;
import com.zyd.game.windowbench.scenario.ScenarioRunner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * <b>场景编排模式</b>的入口：读一份场景脚本，按顺序跑完多步压测并汇总留底。
 * <p>
 * 这是本工程两个运行模式之一，另一个是 {@link SingleRunMain}（单次命令模式）。
 * 两者<b>入口分开</b>，因为它们回答的问题不同：
 * <ul>
 *   <li>单次模式：{"现在这个负载、这个窗口能跑多少"} —— 一条命令一个答案，随手就跑；</li>
 *   <li>编排模式：{"整场评估怎么做"} —— 预热 → 阶梯 → 稳态 → 断言 → 复测，
 *       是<b>有序、有依赖、有判定</b>的流程，需要可重复执行与可对比的归档。</li>
 * </ul>
 * 两者共用底层的"跑一个窗口"能力（{@link com.zyd.game.windowbench.BenchExecutor}）——
 * 这部分共用是有意的：如果各写一份，同一份负载参数在两个入口下会得出不同结果，
 * 那是最难排查的一类偏差。共用的<b>只到执行层</b>；入口、参数风格、报告结构都各自独立。
 *
 * <h2>用法</h2>
 * <pre>
 *   --file=&lt;场景文件&gt;    必填；格式见 scenarios/ 下的示例
 *   --out=&lt;目录&gt;         留底根目录（默认工作目录下的 results）
 * </pre>
 *
 * <h2>退出码</h2>
 * <ul>
 *   <li>0：全部步骤执行完且断言通过；</li>
 *   <li>2：执行完了但有断言失败（报告已写好，供流水线做门禁）；</li>
 *   <li>1：场景文件读不了 / 格式错误等硬失败。</li>
 * </ul>
 * 刻意区分 2 与 1：前者是"测出来了，但不达标"，后者是"根本没测成"，
 * 两者的处理方式完全不同（前者要改配置或查性能，后者要改场景文件）。
 */
public final class ScenarioMain {

    private ScenarioMain() {
    }

    static void main(String[] args) {
        // 与其它入口一致：先把控制台流统一成 UTF-8，否则报告的中文在非 UTF-8 终端下是乱码。
        ConsoleEncoding.apply();
        BenchLog.init();
        try {
            Map<String, String> options = Options.parse(args);
            String file = options.get("file");
            if (file == null || file.isBlank()) {
                // 走 CliFailure：与另外两个入口同一套报错（异常链 + 消息 + 位置 + 怎么调整），
                // 而不是三行各写各的 stderr。
                throw new IllegalArgumentException(
                        "scenario 需要 --file=<场景文件>（可选 --out=<留底目录>）；"
                                + "场景文件格式见 windowbench/scenarios/ 下的示例");
            }
            Path scenarioFile = Path.of(file);
            if (!Files.isRegularFile(scenarioFile)) {
                throw new IllegalArgumentException("场景文件不存在: " + scenarioFile.toAbsolutePath()
                        + "（相对路径按当前工作目录解析）");
            }
            Path resultsRoot = options.containsKey("out")
                    ? Path.of(options.get("out"))
                    : Path.of("results").toAbsolutePath();

            Scenario scenario = Scenario.load(scenarioFile);
            boolean passed = ScenarioRunner.execute(scenario, resultsRoot);
            if (!passed) {
                // 非 0 退出码便于流水线做门禁；但不抛异常 —— 报告已经写好了，
                // 抛异常只会让人以为"没跑完"。
                // 提示行由 ScenarioRunner 在留底关闭前打出（这样它也进 report.txt），这里只管退出码。
                System.exit(2);
            }
        } catch (IOException e) {
            CliFailure.reportAndExit("scenario", new IllegalStateException(
                    "读取场景文件失败: " + e.getMessage(), e));
        } catch (RuntimeException e) {
            // 统一走 CliFailure：异常链 + 最内层消息 + 出错位置 + 怎么调整。
            CliFailure.reportAndExit("scenario", e);
        }
    }
}
