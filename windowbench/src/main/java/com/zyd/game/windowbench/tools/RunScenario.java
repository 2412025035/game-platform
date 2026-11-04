package com.zyd.game.windowbench.tools;

import com.zyd.game.windowbench.BenchLog;
import com.zyd.game.windowbench.CliFailure;
import com.zyd.game.windowbench.ConsoleEncoding;
import com.zyd.game.windowbench.ModuleLocator;
import com.zyd.game.windowbench.Report;
import com.zyd.game.windowbench.scenario.Scenario;
import com.zyd.game.windowbench.scenario.ScenarioRunner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * <b>场景编排模式</b>的 IDE 入口 —— 在 IDE 里点 Run 就能跑整套压测。
 * <p>
 * 这是两个模式之一；另一个是 {@link RunSingle}（单次命令模式）。
 * 本类把场景文件路径写成代码常量，然后转发给
 * {@link com.zyd.game.windowbench.cli.ScenarioMain} ——
 * 于是 IDE 与命令行走的是同一份逻辑。
 *
 * <h2>怎么用</h2>
 * <ol>
 *   <li>把下面的 {@link #SCENARIO_FILE} 指到你的场景文件（{@code scenarios/} 下有示例）；</li>
 *   <li>点 Run / Debug。</li>
 * </ol>
 * 场景文件是纯文本，改了<b>不需要重新编译</b>。
 *
 * <h2>classpath 要求（与命令行启动器不同，容易踩）</h2>
 * 本类是<b>进程内</b>执行：它直接调用编排逻辑，因此运行它的 classpath 必须含本模块的依赖
 * （{@code 上游基础框架工程} 至少要有）。
 * <ul>
 *   <li><b>IDE 里点运行</b>：Maven 依赖自动进 classpath，无需操心；</li>
 *   <li><b>命令行直接跑本类</b>：要自己拼依赖，否则会报
 *       {@code NoClassDefFoundError: ActorRuntimeProfile}；</li>
 *   <li><b>命令行不想拼依赖</b>：用 {@code ClasspathLauncher scenario --file=...} ——
 *       启动器只需要本模块的 classes，它会自己装配业务 classpath。</li>
 * </ul>
 *
 * <h2>退出码</h2>
 * 有断言失败时非 0（2），便于接进流水线做门禁。
 */
public final class RunScenario {

    // ======================================================================
    // 改这里 ↓
    // ======================================================================

    /**
     * 要执行的场景文件（相对本模块或磁盘绝对路径）。
     * <p>
     * 可选示例：
     * <ul>
     *   <li>{@code scenarios/sworn-capacity.xml} —— Sworn 模块容量评估（含模块额度闸门、背压边界）</li>
     *   <li>{@code scenarios/sworn-window-ladder.xml} —— Sworn 窗口阶梯</li>
     *   <li>{@code scenarios/_selfcheck-assert-fail.xml} —— 断言失败路径自检</li>
     * </ul>
     */
    private static final String SCENARIO_FILE = "scenarios/sworn-capacity.xml";

    // ======================================================================
    // 改这里 ↑
    // ======================================================================

    private RunScenario() {
    }

    public static void main(String[] args) {
        // 与其它入口一致：先统一控制台编码、再装日志（IDE 点 Run 时也走这条路）。
        ConsoleEncoding.apply();
        BenchLog.init();
        try {
            Path scenarioFile = resolve(args);
            Report.line("载入场景: " + scenarioFile.toAbsolutePath());
            Scenario scenario = Scenario.load(scenarioFile);
            boolean passed = ScenarioRunner.execute(scenario, scenarioFile.toAbsolutePath().getParent().getParent()
                    .resolve("results"));
            if (!passed) {
                // 结论行由 ScenarioRunner 在留底关闭前打出（也进 report.txt），这里只返回退出码。
                System.exit(2);
            }
        } catch (IOException | RuntimeException e) {
            // 过去这里直接 throws IOException：IDE 里看到的是原始堆栈，与其它入口的报错风格不一致。
            CliFailure.reportAndExit("scenario(IDE)", e);
        }
    }

    /**
     * 解析场景文件位置：命令行参数优先，其次用常量；相对路径按"模块目录"与"当前工作目录"依次尝试。
     * <p>
     * 两个候选位置都试，是因为 IDE 运行的工作目录可能是模块目录也可能是项目根，
     * 写死一个必然在其中一种情况下找不到文件。
     */
    private static Path resolve(String[] args) {
        String configured = args.length > 0 && !args[0].isBlank() ? args[0] : SCENARIO_FILE;
        Path raw = Path.of(configured);
        if (raw.isAbsolute()) {
            return requireExists(raw);
        }
        Path fromCwd = Path.of("").toAbsolutePath().resolve(raw);
        if (Files.isRegularFile(fromCwd)) {
            return fromCwd;
        }
        Path moduleDir = locateModuleDir();
        return requireExists(moduleDir.resolve(raw));
    }

    private static Path requireExists(Path path) {
        if (!Files.isRegularFile(path)) {
            throw new IllegalArgumentException("场景文件不存在: " + path.toAbsolutePath());
        }
        return path;
    }

    /**
     * 从当前目录向上找到本模块目录 —— 见 {@link ModuleLocator}（按源码标记定位，不按目录名）。
     */
    private static Path locateModuleDir() {
        return ModuleLocator.locate();
    }
}
