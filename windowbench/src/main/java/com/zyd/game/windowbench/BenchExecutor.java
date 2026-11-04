package com.zyd.game.windowbench;

import com.zyd.game.actor.ActorRuntimeProfile;

import org.apache.logging.log4j.Logger;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 基准执行器：跑<b>一个窗口</b>的一次负载并返回结果。
 * <p>
 * 单独成类的原因：两个模式入口（{@link com.zyd.game.windowbench.cli.SingleRunMain} 与
 * {@code cli.ScenarioMain}）都需要"跑一次"这个能力。
 * 之前它埋在单次模式的入口类内部，编排器只能复制一份 —— 复制出来的第二份必然与第一份漂移。
 *
 * <h2>为什么每个窗口要 fork 一个 JVM</h2>
 * {@link com.zyd.game.actor.ActorRuntimeConfig} 是<b>进程级单例</b>，
 * 且 {@code ActorRuntime} 是包内可见实现（外部无法注入窗口）。所以"换窗口"只能换进程。
 * 代价是每个窗口一次 JVM 启动；换来的是每个窗口都走<b>与生产完全相同</b>的路径：
 * 读 {@code actor/actor_runtime.xml} → 推导窗口 → 建 runtime。
 * <p>
 * 临时的测试配置放在临时目录并置于子进程 classpath 最前 ——
 * 因此<b>不修改也不依赖</b>生产配置文件。
 */
public final class BenchExecutor {

    private static final Logger LOG = BenchLog.of(BenchExecutor.class);
    /**
     * 需要转发给子进程的系统属性前缀。
     * <p>
     * 为什么只转发这个前缀：子进程是独立 JVM，{@code -D} 不会被继承，
     * 而"观测/调优开关"（例如 {@code com.zyd.game.actor.modulePermitReportMillis}）必须能传到被测进程，
     * 否则命令行上写它会被静默忽略。反过来，把父进程的全部属性都转过去会让子进程变成父进程的镜像，
     * 父进程的 {@code -Djava.*} / {@code -Duser.*} 会与上面显式设置的值冲突。
     */
    /**
     * 需要转发给被测进程的属性前缀（<b>可以有多个</b>）。
     * <p>
     * 2026-10-21 加了第二个前缀（{@code com.zyd.game.actor.}）：actor 的观测开关属于被测引擎，
     * 而本工具自己的属性前缀是 {@code windowbench.} —— 只留一个就会出现
     * "命令行传了、被测进程没收到"，而那正是 2026-09-29 踩过的坑
     * （当时误判成"代码没生效"，实际是属性没传过去）。
     * <p>
     * <b>新增"给被测进程用的开关"时，属性名必须落在这两个前缀之一</b>，否则静默不生效。
     */
    private static final String[] FORWARDED_CHILD_PROPERTY_PREFIXES = {"windowbench.", "com.zyd.game.actor."};

    private BenchExecutor() {
    }

    /**
     * 这个系统属性要不要转发给被测进程（见 {@link #FORWARDED_CHILD_PROPERTY_PREFIXES}）。
     * <p>
     * 抽成方法而不是在循环里写两个 {@code startsWith}：以后加前缀只改一处，
     * 而且用例能直接断言"新前缀真的被算进去了"（我 2026-10-21 加
     * {@code com.zyd.game.actor.} 时就是这么验的 —— 只加常量不加判定的话，
     * 表现是"命令行传了、子进程没收到"，与 2026-09-29 那个坑一模一样）。
     */
    static boolean isForwardedChildProperty(String name) {
        if (name == null) {
            return false;
        }
        for (String prefix : FORWARDED_CHILD_PROPERTY_PREFIXES) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 跑一个窗口并返回结果。
     * <p>
     * 子进程的 stdout 会实时透传到本进程：协议行被解析成 {@link BenchResult}，
     * <b>其余行原样转写到报告出口</b>（{@link Report}），因此"子进程内部发生了什么"
     * （框架日志、子进程自己的诊断）在 {@code report.txt} 与场景报告里都能看到。
     * 只在子进程没回传结果时才把这些行拼进异常消息里 —— 那时它们是唯一的现场。
     *
     * @throws IllegalStateException 子进程未回传结果（含子进程的原始输出，便于定位）
     */
    public static BenchResult run(BenchPlan plan) {
        Path configDir;
        try {
            configDir = writeTempConfig(plan);
        } catch (IOException e) {
            throw new IllegalStateException("生成临时配置失败", e);
        }
        Path argFile;
        try {
            argFile = writeChildArgFile(plan, configDir);
        } catch (IOException e) {
            deleteQuietly(configDir);
            throw new IllegalStateException("生成子进程参数文件失败", e);
        }

        // 用 @argfile 而不是命令行传参：接真实业务时 classpath 可能有几百个 jar，
        // 直接拼在命令行上会超过 Windows 的 32K 限制（报 "The filename or extension is too long"）。
        List<String> command = new ArrayList<>();
        command.add(javaExecutable());
        command.add("@" + argFile.toAbsolutePath());

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectErrorStream(true);
        BenchResult result = null;
        StringBuilder output = new StringBuilder();
        try {
            Process process = builder.start();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    BenchResult parsed = BenchResult.decode(line);
                    if (parsed != null) {
                        result = parsed;
                    } else if (!line.isBlank()) {
                        // 转写到报告出口：子进程的输出会随父进程 stdout 一起进 report.txt。
                        // 过去这里只攒在 StringBuilder 里、且只在"没拿到结果"的失败路径上才给人看，
                        // 与类注释写的"其余输出直通"不符 —— 成功时子进程现场是凭空消失的。
                        Report.line(line);
                        output.append(line).append(System.lineSeparator());
                    }
                }
            }
            int exit = process.waitFor();
            if (result == null) {
                throw new IllegalStateException(
                        "子进程未回传结果（exit=" + exit + "）。原始输出：" + System.lineSeparator() + output);
            }
            if (exit != 0) {
                LOG.warn("子进程 exit={}，结果可能不完整", exit);
            }
            return result;
        } catch (IOException e) {
            throw new IllegalStateException("启动子进程失败: " + e, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待子进程被中断", e);
        } finally {
            deleteQuietly(configDir);
        }
    }

    /**
     * 写子进程参数文件（{@code java @argfile} 格式）。
     * <p>
     * 必须用参数文件：接真实业务时 classpath 可能包含几百个 jar，长度远超 Windows 命令行 32K 上限。
     * 参数文件里每行一个 token，含空格或引号的值用双引号包住。
     */
    static Path writeChildArgFile(BenchPlan plan, Path configDir) throws IOException {
        List<String> options = new ArrayList<>();
        options.add("-cp");
        options.add(childClasspath(configDir));
        // 中文报告与错误信息需要显式指定控制台流编码（JEP 400 只改 file.encoding）。
        options.add("-Dstdout.encoding=UTF-8");
        options.add("-Dstderr.encoding=UTF-8");
        options.add("-Duser.language=en");
        options.add("-Duser.country=US");
        // 追加 classpath 以系统属性传给子进程（子进程读它拼自己的 classpath）。
        String extra = System.getProperty(Options.EXTRA_CLASSPATH_PROPERTY);
        if (extra != null && !extra.isBlank()) {
            options.add("-D" + Options.EXTRA_CLASSPATH_PROPERTY + "=" + extra);
        }
        // 转发 windowbench.* / actor 的观测属性给子进程：子进程是独立 JVM，<b>不继承</b>父进程的 -D。
        // 不转发的话，命令行上写的 -Dcom.zyd.game.actor.modulePermitReportMillis=2000 会被<b>静默忽略</b>，
        // 表现是"我明明调了上报周期，日志还是 60 秒一行"（2026-09-29 实测踩到，
        // 当时的误判方向是"代码没生效"，实际是属性没传到子进程）。
        // 只转发上面那两个前缀而不是全部属性：全部转发会把子进程变成父进程的镜像，
        // 父进程的 -Djava.* / -Duser.* 之类会被带进去，与上面显式设置的值冲突。
        for (String name : System.getProperties().stringPropertyNames()) {
            if (isForwardedChildProperty(name)) {
                options.add("-D" + name + "=" + System.getProperty(name));
            }
        }
        options.add(BenchRunner.class.getName());
        options.addAll(List.of(plan.toChildArgs("run")));

        StringBuilder sb = new StringBuilder();
        for (String option : options) {
            sb.append(quoteForArgFile(option)).append(System.lineSeparator());
        }
        Path argFile = configDir.resolve("child-args.txt");
        Files.writeString(argFile, sb.toString(), StandardCharsets.UTF_8);
        return argFile;
    }

    /**
     * 参数文件里的引号规则：含空格或引号的值必须用双引号包住，内部反斜杠要转义。
     */
    private static String quoteForArgFile(String value) {
        if (value.indexOf(' ') < 0 && value.indexOf('\t') < 0 && value.indexOf('"') < 0) {
            return value;
        }
        return '"' + value.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    /**
     * 为指定窗口生成临时配置文件目录。
     * <p>
     * 关键点：把 {@code maxConcurrentTasks} 写成<b>显式值</b>而不是调 windowFactor ——
     * 显式值会绕过自动推导与 IO 下界，因此窗口精确等于要测的数字，不会因为核数取整而偏移。
     * 其余配置项照抄生产 XML 的形状，保证"只改窗口"这一个变量。
     */
    static Path writeTempConfig(BenchPlan plan) throws IOException {
        Path dir = Files.createTempDirectory("windowbench-config-");
        Path configDir = dir.resolve("actor");
        Files.createDirectories(configDir);
        String xml = configXml(plan);
        Files.writeString(configDir.resolve("actor_runtime.xml"), xml, StandardCharsets.UTF_8);
        return dir;
    }

    /**
     * 生成测试用 XML：被测档位用显式窗口，另一档位保持自动推导。
     * <p>
     * <b>额度怎么分（2026-09-21 改，配合框架的额度预算校验）</b>：框架要求同一档位
     * {@code Σ(各模块额度) <= 窗口}，所以这里把预算切成"驱动模块 1 + 被测模块 其余全部"：
     * <ul>
     *   <li>{@code Common}（驱动模块 {@code windowbench} 用）固定写 <b>1</b> ——
     *       它几乎不接业务消息，给它 1 个额度就够，且保证不会成为意外瓶颈；</li>
     *   <li>被测模块（{@link BenchPlan#effectiveTargetModule()}）拿到
     *       {@code 窗口 - 1}（{@link BenchPlan#effectiveModulePermit()} 为"不限制"时）
     *       或显式指定的额度。</li>
     * </ul>
     * 于是"不限制"被测模块 = 它可以用掉几乎整个窗口，{@code sweep} 测到的仍是<b>窗口</b>的能力。
     * <p>
     * <b>旧写法为什么必须改</b>：过去 {@code Common} 与被测模块都写 {@code Integer.MAX_VALUE}，
     * 靠"窗口按分母收敛"来收尾。分母取消后那个配置直接超预算，子进程会在模块登记期抛异常。
     * 这类"工具自己生成的配置不合法"的问题不会在单测里暴露（单测只比对 XML 文本），
     * 只会等到真跑一次才炸 —— 所以这里显式留了 {@code BenchExecutorConfigTest} 守住它。
     * <p>
     * 模块额度走<b>按模块覆盖</b>（{@code <Module name="被测模块" .../>}）而不是只写 {@code Common}：
     * 这样"扫业务模块的额度需求"只需要换一个模块名，不必改业务代码 —— 也正是
     * {@code advise} 命令能对真实模块出建议的原因。
     */
    static String configXml(BenchPlan plan) {
        String tested = plan.profile() == ActorRuntimeProfile.SWORN ? "Sworn" : "Global";
        String other = "Sworn".equals(tested) ? "Global" : "Sworn";
        int window = Math.max(1, plan.window());
        int targetPermit = Math.max(1, Math.min(plan.effectiveModulePermit(), window - DRIVER_MODULE_PERMIT));
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sb.append("<ActorRuntimeConfig>\n");
        sb.append("    <Common readyQueueCapacity=\"").append(plan.readyQueueCapacity())
                .append("\" moduleMaxConcurrentTasks=\"").append(DRIVER_MODULE_PERMIT)
                .append("\" windowFactor=\"2\"/>\n");
        sb.append("    <Module name=\"").append(plan.effectiveTargetModule())
                .append("\" maxConcurrentTasks=\"").append(targetPermit).append("\"/>\n");
        sb.append(profileXml(tested, plan.window(), plan.mailboxCapacity()));
        sb.append(profileXml(other, 0, plan.mailboxCapacity()));
        sb.append("</ActorRuntimeConfig>\n");
        return sb.toString();
    }

    /**
     * 驱动模块（模拟负载自己那个 module）分到的额度。
     * <p>
     * 取 1 的理由：它几乎不接业务消息（负载投给被测模块），所以 1 个就够；
     * 而它<b>必须</b>占用预算 —— 写 0 会被框架当成非法额度直接拒绝。
     * 留 1 给它的同时，被测模块拿 {@code 窗口 - 1}，两者之和恰好等于窗口。
     */
    static final int DRIVER_MODULE_PERMIT = 1;

    /**
     * 单个档位节点。{@code window <= 0} 表示自动推导（不测的档位用）。
     */
    private static String profileXml(String name, int window, int mailboxCapacity) {
        return "    <" + name + " maxConcurrentTasks=\"" + Math.max(0, window)
                + "\" maxMessagesPerSchedule=\"24\" mailboxCapacity=\"" + mailboxCapacity
                + "\" lifecycle=\"ALWAYS_ALIVE\""
                + " mailboxRecyclerCheckMs=\"-1\" recycleTrigger=\"FIXED_INTERVAL_ONLY\""
                + " recycleCountTriggerThreshold=\"0\" recycleCountTriggerMinGrowth=\"1\""
                + " recycleCountTriggerCooldownMs=\"180000\" recyclePressurePermitUsagePercent=\"90\""
                + " recyclePressureReadyQueueUsagePercent=\"80\" recyclePressureTriggerCooldownMs=\"10000\"/>\n";
    }

    /**
     * 子进程 classpath：临时配置目录在最前，之后是本进程原有 classpath 与用户追加的路径。
     * <p>
     * 顺序很重要 —— classpath 上先出现的 {@code actor/actor_runtime.xml} 生效，
     * 这也是"测试不修改生产配置"的实现方式。
     */
    static String childClasspath(Path configDir) {
        StringBuilder cp = new StringBuilder(configDir.toAbsolutePath().toString());
        String current = System.getProperty("java.class.path");
        if (current != null && !current.isBlank()) {
            cp.append(java.io.File.pathSeparator).append(current);
        }
        String extra = System.getProperty(Options.EXTRA_CLASSPATH_PROPERTY);
        if (extra != null && !extra.isBlank()) {
            cp.append(java.io.File.pathSeparator).append(extra);
        }
        return cp.toString();
    }

    private static String javaExecutable() {
        String home = System.getProperty("java.home");
        String binary = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
                ? "java.exe" : "java";
        return Path.of(home, "bin", binary).toString();
    }

    private static void deleteQuietly(Path dir) {
        try (var stream = Files.walk(dir)) {
            stream.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 临时目录清理失败不影响基准结论。
                }
            });
        } catch (IOException ignored) {
            // 同上。
        }
    }
}
