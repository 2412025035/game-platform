package com.zyd.game.windowbench;

import com.zyd.game.windowbench.cli.ScenarioMain;
import com.zyd.game.windowbench.cli.SingleRunMain;

import com.zyd.game.windowbench.ConsoleEncoding;
import com.zyd.game.windowbench.Report;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 通用启动器：装配"业务模块 + 依赖"的完整 classpath，再按<b>模式</b>启动对应入口。
 * <p>
 * 它自己<b>不依赖任何第三方依赖</b>（只用 JDK + 本模块里同样只用 JDK 的类），所以启动命令很短：
 * <pre>
 *   # 单次命令模式
 *   java -cp windowbench\target\classes ...ClasspathLauncher single sweep --io=10
 *
 *   # 场景编排模式
 *   java -cp windowbench\target\classes ...ClasspathLauncher scenario --file=scenarios\x.xml
 * </pre>
 * <b>这条"只用 JDK"的约束不是风格问题，是硬约束</b>：启动器跑在"classpath 还没装配好"的时刻，
 * 此刻 classpath 上只有 {@code windowbench/target/classes} 自己 —— 任何第三方依赖
 * （log4j、Netty、protobuf…）都会以 {@code NoClassDefFoundError} 的形式失败。
 * 实测踩过：在本类里加一个 {@code BenchLog.of(...)} 字段，启动器立刻
 * {@code NoClassDefFoundError: org/apache/logging/log4j/core/appender/ConsoleAppender$Target}。
 * 因此本类：
 * <ul>
 *   <li>不用 {@link BenchLog}（要 log4j-core）—— 日志由<b>子进程</b>入口初始化，它们才有完整依赖；</li>
 *   <li>可以用 {@link ConsoleEncoding} 与 {@link Report}（它们只 import JDK），
 *       于是启动器自己的中文不会乱码、格式与报告正文一致；</li>
 *   <li>失败信息直接写 {@code System.err}（此时还没有报告设施，且退出码 1 要立刻可见）。</li>
 * </ul>
 *
 * <h2>两个模式，两个入口</h2>
 * <table border="1">
 *   <caption>启动器支持的两个模式</caption>
 *   <tr><th>模式参数</th><th>入口类</th><th>回答的问题</th></tr>
 *   <tr><td>{@code single}</td><td>{@link SingleRunMain}</td>
 *       <td>现在这个负载、这个窗口能跑多少</td></tr>
 *   <tr><td>{@code scenario}</td><td>{@link ScenarioMain}</td>
 *       <td>整场评估怎么做（有序、有依赖、有判定）</td></tr>
 * </table>
 * 启动器只做"装配 classpath + 转发参数"，不含任何模式逻辑 ——
 * 于是新增模式只需加一个入口类并在 {@link Mode} 里登记。
 *
 * <h2>启动器专有参数（不会转发给模式入口）</h2>
 * <pre>
 *   --modulesRoot=&lt;dir&gt;   模块根目录（默认自动向上查找 server 目录）
 *   --mavenRepo=&lt;dir&gt;     追加 Maven 本地仓库（可重复；默认取 MAVEN_REPO 与 ~/.m2/repository）
 *   --refreshClasspath    忽略缓存，重新装配 classpath
 *   --dryRun              只打印将要执行的命令，不真正运行（排查 classpath 用）
 * </pre>
 */
public final class ClasspathLauncher {

    /**
     * 允许通过环境变量注入的额外 classpath（子进程会继承环境变量）。
     */
    private static final String EXTRA_CLASSPATH_ENV = "WINDOWBENCH_EXTRA_CLASSPATH";

    /**
     * 运行模式：模式名 → 入口类。
     */
    private enum Mode {
        /**
         * 单次命令模式。
         */
        SINGLE("single", SingleRunMain.class),
        /**
         * 场景编排模式。
         */
        SCENARIO("scenario", ScenarioMain.class);

        private final String token;
        private final Class<?> mainClass;

        Mode(String token, Class<?> mainClass) {
            this.token = token;
            this.mainClass = mainClass;
        }

        private static Mode of(String raw) {
            for (Mode mode : values()) {
                if (mode.token.equalsIgnoreCase(raw)) {
                    return mode;
                }
            }
            throw new IllegalArgumentException(
                    "未知模式: " + raw + "（可用 single / scenario）");
        }
    }

    private ClasspathLauncher() {
    }

    public static void main(String[] args) {
        // 最要紧的一处：启动器自己的中文输出（参数回显、用法说明）走的就是这两个流。
        // 它给子进程传 -Dstdout.encoding=UTF-8，自己却用平台编码 —— 那是"同一终端里两套编码"。
        ConsoleEncoding.apply();
        // 这里刻意<b>不</b>调 BenchLog.init()：启动器运行在"classpath 还没装配好"的时刻，
        // 日志要 log4j-core，而此刻它不在启动器的 classpath 上（实测直接
        // NoClassDefFoundError: ConsoleAppender$Target）。日志由子进程入口初始化 —— 它们才有完整依赖。
        try {
            run(args);
        } catch (IOException e) {
            // 启动器的失败必须立刻可见且落在 stderr：此时报告设施（RunRecorder）还没建立，
            // 而退出码 1 是流水线判断"没启动起来"的依据。
            System.err.println("启动失败: " + e.getMessage());
            e.printStackTrace(System.err);
            System.exit(1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("启动被中断：等待子进程时收到 interrupt。");
            System.exit(1);
        } catch (IllegalArgumentException e) {
            System.err.println("参数错误: " + e.getMessage());
            printUsage();
            System.exit(1);
        }
    }

    private static void run(String[] args) throws IOException, InterruptedException {
        if (args.length == 0 || "--help".equals(args[0]) || "-h".equals(args[0])) {
            printUsage();
            return;
        }
        Mode mode = Mode.of(args[0]);

        List<String> forwarded = new ArrayList<>();
        Path modulesRoot = null;
        List<Path> mavenRepos = new ArrayList<>(ClasspathAssembler.defaultMavenRepos());
        boolean refresh = false;
        boolean dryRun = false;

        for (int i = 1; i < args.length; i++) {
            String arg = args[i];
            if (arg.startsWith("--modulesRoot=")) {
                modulesRoot = Path.of(value(arg));
            } else if (arg.startsWith("--mavenRepo=")) {
                mavenRepos.add(0, Path.of(value(arg)));
            } else if ("--refreshClasspath".equals(arg)) {
                refresh = true;
            } else if ("--dryRun".equals(arg)) {
                dryRun = true;
            } else {
                forwarded.add(arg);
            }
        }

        if (modulesRoot == null) {
            modulesRoot = ClasspathAssembler.discoverModulesRoot(Path.of("").toAbsolutePath());
        }
        // 模块目录按「源码标记」定位，不按目录名：本副本的目录叫 windowbench，
        // 而 modulesRoot 指向的是业务模块的父目录（本副本里通常没有业务模块）。
        Path moduleDir = ModuleLocator.locate();
        Path classpathCache = moduleDir.resolve("target").resolve(ClasspathAssembler.CACHE_FILE_NAME);
        Path requiredJars = moduleDir.resolve("loads").resolve(ClasspathAssembler.REQUIRED_JARS_FILE);
        Path benchClasses = moduleDir.resolve("target").resolve("classes");
        if (!Files.isDirectory(benchClasses)) {
            throw new IllegalStateException(
                    "未找到 windowbench 编译产物：" + benchClasses + System.lineSeparator()
                            + "请先构建： cd " + moduleDir.getParent() + " && mvn -pl "
                            + ModuleLocator.MODULE_DIR_NAME + " -am install -DskipTests");
        }

        Report.line("模式         : " + mode.token + " -> " + mode.mainClass.getSimpleName());
        Report.line("modulesRoot  : " + modulesRoot);
        String assembled = ClasspathAssembler.assemble(
                modulesRoot, mavenRepos, requiredJars, classpathCache, refresh);

        String extra = System.getenv(EXTRA_CLASSPATH_ENV);
        String fullClasspath = (extra == null || extra.isBlank())
                ? assembled
                : assembled + java.io.File.pathSeparator + extra.trim();
        Report.line("classpath 条目数: "
                + fullClasspath.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator)).length);

        String[] modeArgs = forwarded.toArray(new String[0]);
        // 由启动器指定留底目录：它知道模块位置，比让入口类猜工作目录可靠。仅当用户没显式给时注入。
        if (java.util.Arrays.stream(modeArgs).noneMatch(a -> a.startsWith("--out="))) {
            List<String> merged = new ArrayList<>(List.of(modeArgs));
            merged.add("--out=" + moduleDir.resolve("results").toAbsolutePath());
            modeArgs = merged.toArray(new String[0]);
        }
        Path argFile = writeArgFile(moduleDir, mode, fullClasspath, modeArgs);

        List<String> command = new ArrayList<>();
        command.add(javaExecutable());
        command.add("@" + argFile.toAbsolutePath());
        if (dryRun) {
            // --dryRun 的产物是"给人对照的命令"，属于报告正文（不是日志）。
            Report.line("--dryRun：将要执行的参数文件内容（" + argFile.toAbsolutePath() + "）：");
            Report.block(Files.readString(argFile, StandardCharsets.UTF_8));
            return;
        }
        Report.line("启动 " + mode.mainClass.getSimpleName()
                + "（classpath 已装配，下面开始是子进程输出）: " + String.join(" ", modeArgs));
        Report.blank();

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.inheritIO();
        Process process = builder.start();
        int exit = process.waitFor();
        if (exit != 0) {
            System.exit(exit);
        }
    }

    /**
     * 把 java 选项写进参数文件。
     * <p>
     * 必须用 {@code @argfile}：classpath 有数百个条目（数十 KB），
     * 直接拼在命令行上会超过 Windows 的 32K 限制，报
     * "The filename or extension is too long"。
     */
    private static Path writeArgFile(Path moduleDir, Mode mode, String classpath, String[] modeArgs)
            throws IOException {
        List<String> options = new ArrayList<>();
        options.add("-cp");
        options.add(classpath);
        // 中文输出必须显式指定控制台流编码：JEP 400 只把 file.encoding 默认成 UTF-8。
        options.add("-Dstdout.encoding=UTF-8");
        options.add("-Dstderr.encoding=UTF-8");
        options.add("-Duser.language=en");
        options.add("-Duser.country=US");
        options.add(mode.mainClass.getName());
        options.addAll(List.of(modeArgs));

        StringBuilder sb = new StringBuilder();
        for (String option : options) {
            sb.append(quote(option)).append(System.lineSeparator());
        }
        Path target = moduleDir.resolve("target");
        Files.createDirectories(target);
        Path argFile = target.resolve("launcher-args.txt");
        Files.writeString(argFile, sb.toString(), StandardCharsets.UTF_8);
        return argFile;
    }

    /**
     * 参数文件里的引号规则：含空白或引号的值用双引号包住，内部反斜杠与引号转义。
     */
    private static String quote(String value) {
        if (value.indexOf(' ') < 0 && value.indexOf('\t') < 0 && value.indexOf('"') < 0) {
            return value;
        }
        return '"' + value.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    private static String javaExecutable() {
        String home = System.getProperty("java.home");
        String binary = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
                ? "java.exe" : "java";
        return Path.of(home, "bin", binary).toString();
    }

    private static String value(String arg) {
        return arg.substring(arg.indexOf('=') + 1);
    }

    private static void printUsage() {
        Report.line("用法: java -cp <windowbench>/target/classes "
                + ClasspathLauncher.class.getName() + " <模式> [参数...]");
        Report.blank();
        Report.line("模式：");
        Report.line("  single     单次命令模式（" + SingleRunMain.class.getSimpleName() + "）");
        Report.line("             子命令: sweep / single / calibrate / moduleGate / discover / template");
        Report.line("  scenario   场景编排模式（" + ScenarioMain.class.getSimpleName() + "）");
        Report.line("             参数:   --file=<场景文件>");
        Report.blank();
        Report.line("启动器专有参数：");
        Report.line("  --modulesRoot=<dir>   业务模块的父目录（默认向上找 server；本副本没有业务模块）");
        Report.line("  --mavenRepo=<dir>     追加 Maven 本地仓库（可重复）");
        Report.line("  --refreshClasspath    忽略缓存重新装配 classpath");
        Report.line("  --dryRun              只打印将要执行的命令");
        Report.blank();
        Report.line("例：");
        Report.line("  ... ClasspathLauncher single sweep --profile=CRITICAL "
                + "--adapterClass=...MyActorLoad --actors=2000 --messages=100000");
        Report.line("  ... ClasspathLauncher scenario "
                + "--file=windowbench\\scenarios\\<你的场景>.xml");
        Report.blank();
        Report.line("IDE 里也可以直接点运行（参数写在代码常量区，无需拼 classpath）：");
        Report.line("  tools.RunSingle                单次命令模式");
        Report.line("  tools.RunScenario              场景编排模式");
        Report.line("  tools.GenerateAdapterSkeleton  生成适配器骨架");
    }
}
