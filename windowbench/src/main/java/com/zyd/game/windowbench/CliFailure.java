package com.zyd.game.windowbench;

import java.io.PrintStream;
import java.util.Locale;

/**
 * 命令行失败的报告：把"失败: 1 &gt; 0"这种看不懂的一句话，变成"是什么 / 在哪 / 怎么调整"。
 * <p>
 * 为什么要单独一个类：三套模式的入口各自写了一遍 {@code catch (RuntimeException e) { print(e.getMessage()) }}，
 * 而 {@code e.getMessage()} 经常是<b>被测框架的前置校验文本</b>（例如 {@code Preconditions.checkArgument(x > 0)}
 * 抛出的 {@code IllegalArgumentException("1 > 0")}）—— 它既没说清是哪个类、哪一行抛的，
 * 也没说用户该改什么。实测踩过：在 IDE 里点 Run 跑 {@code SingleRunMain} 只得到"失败: 1 > 0"，
 * 完全无从下手。
 *
 * <h2>输出分四段</h2>
 * <ol>
 *   <li><b>异常链</b>：从最外层到最内层（内层才是真因）；</li>
 *   <li><b>信息</b>：优先取最内层的非空消息；</li>
 *   <li><b>定位</b>：最内层的栈顶 {@code 类.方法(文件:行)} —— 直接指向要看的代码；</li>
 *   <li><b>怎么调整</b>：按异常类型/消息特征给出具体动作（改哪个参数、看哪个文件），
 *       给不出就明说"像是压测端自己的缺陷，请贴完整栈"，而不是编一句废话。</li>
 * </ol>
 * 完整调用栈默认只打前几帧（控制台可读），需要时用
 * {@code -Dwindowbench.stacktrace=true} 打开全栈。
 *
 * <h2>为什么这里直接写 System.err，而不是走日志（{@link BenchLog}）</h2>
 * <ul>
 *   <li>它要<b>立刻可见</b>：流水线靠它判断"这一轮没测成"（退出码 1），日志设施本身可能正是坏的那一个；</li>
 *   <li>它要留在 <b>stderr</b> 上：标准错误是"这次运行失败了"的语义通道，与报告正文（stdout）分开，
 *       重定向时不会把失败混进报告数字里；</li>
 *   <li>它要能进 {@code report.txt}：{@link RunRecorder} 的 tee 同时接管 stdout 与 stderr，
 *       所以走 stderr 一样会被留底。</li>
 * </ul>
 */
public final class CliFailure {

    /** 打开完整调用栈的系统属性。 */
    public static final String STACKTRACE_PROPERTY = "windowbench.stacktrace";

    /** 默认打印的栈帧数（够看到"从哪进来到失败点"）。 */
    private static final int FRAME_LIMIT = 12;

    private CliFailure() {
    }

    /**
     * 报告一次失败并结束进程（退出码 1）。
     *
     * @param command 正在执行的命令（例如 {@code sweep} / {@code scenario} / {@code fleet}）
     */
    public static void reportAndExit(String command, Throwable failure) {
        report(command, failure);
        System.exit(1);
    }

    /**
     * 报告一次失败（不结束进程，便于用例/内嵌调用）。
     */
    public static void report(String command, Throwable failure) {
        PrintStream err = System.err;
        Throwable root = deepest(failure);
        err.println();
        err.println("命令失败 : " + command);
        err.println("  异常链 : " + typeChain(failure));
        err.println("  信息   : " + describeMessage(failure));
        err.println("  定位   : " + location(root, failure));
        String hint = hintFor(root, describeMessage(failure));
        err.println("  怎么调整: " + hint);
        printStack(err, failure);
    }

    /**
     * 依异常类型与消息给"下一步做什么"。给不出具体动作时也要说清"这不是配置问题"。
     */
    static String hintFor(Throwable root, String message) {
        String text = message == null ? "" : message.toLowerCase(Locale.ROOT);
        if (root instanceof ClassNotFoundException || root instanceof NoClassDefFoundError) {
            return "classpath 不完整：命令行请经 ClasspathLauncher 启动；IDE 里请确认模块依赖已解析"
                    + "（Maven 面板 Reload 后重新 Build）。";
        }
        if (root instanceof java.io.IOException || text.contains("classpath")) {
            return "文件/classpath 问题：确认工作目录、--out 结果目录可写、依赖模块已 build（target/classes 存在）。";
        }
        // XML 语法错误要单独给一句：报错来自 SAX 解析器，原文（"The string \"--\" is not permitted
        // within comments."）是英文的、也不说怎么改。实测踩过：在模块清单的注释里写了命令行选项的
        // "--targets=..."，整份清单直接解析失败。
        if (root instanceof org.xml.sax.SAXParseException || text.contains("not permitted within comments")
                || text.contains("content is not allowed") || text.contains("element type")) {
            return "XML 语法错误（模块清单 / 场景文件 / 配置文件）：最常见三种 —— "
                    + "注释里出现连续两个减号（XML 不允许，写命令行选项时要避开）、"
                    + "标签未闭合或拼错、属性值用了中文引号。按'定位'里的行列号打开对应文件改。";
        }
        // 抛点在 JDK 内部、而调用方是压测端自己的代码 → 基本可以断定是压测端调用 JDK API 的用法错误。
        // 实测案例：无参数跑入口类时 Arrays.copyOfRange(args, 1, 0) 抛 IllegalArgumentException("1 > 0")，
        // 那时如果提示"参数不合法"，用户会去对着参数表查半天，而真正要修的是代码。
        if (topFrameIsJdk(root) && hasHarnessFrame(root)) {
            return "像是压测端自己的缺陷（对 JDK API 的用法/边界错误，不是你的参数问题）："
                    + "'定位'指向压测端那一帧，请修那里；需要完整栈就加 -D" + STACKTRACE_PROPERTY + "=true。";
        }
        if (looksLikeFrameworkPrecondition(message)) {
            return "这是被测框架的前置校验（Preconditions.checkArgument）没通过 —— "
                    + "'定位'那行的类.方法就是校验点。先看它要求的取值范围，再调对应参数"
                    + "（窗口/actor 数/邮箱容量这类）。";
        }
        if (root instanceof IllegalArgumentException) {
            if (text.contains("未知") || text.contains("必须") || text.contains("不能")
                    || text.contains("无法解析") || text.contains("应该是")) {
                return "参数值不合法：按提示改参数（--help 列出全部选项与默认值）。"
                        + "在 IDE 里跑就在 tools/RunSingle 的 ARGS 常量里改。";
            }
            return "参数不合法。用 --help 核对选项名与取值（注意键名不带 --，值用 = 连接）。";
        }
        if (text.contains("actor_runtime") || text.contains("window")) {
            return "框架配置问题：看 actor/actor_runtime.xml 与 --window/--actors 的关系"
                    + "（窗口 > 可用 actor 数时压不满；详情见 README §4）。";
        }
        if (root instanceof NullPointerException || root instanceof IndexOutOfBoundsException
                || root instanceof ClassCastException) {
            return "像是压测端自己的缺陷（不是你的参数问题）：请把完整调用栈"
                    + "（-D" + STACKTRACE_PROPERTY + "=true）贴出来。";
        }
        return "看不出是配置问题还是缺陷：先看'定位'那一行，必要时加 -D" + STACKTRACE_PROPERTY + "=true 取完整栈。";
    }

    private static boolean topFrameIsJdk(Throwable root) {
        StackTraceElement[] frames = root.getStackTrace();
        if (frames.length == 0) {
            return false;
        }
        return isJdkFrame(frames[0]);
    }

    private static boolean hasHarnessFrame(Throwable root) {
        for (StackTraceElement frame : root.getStackTrace()) {
            if (frame.getClassName().startsWith(HARNESS_PACKAGE_PREFIX)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 本工具自身类的包前缀。
     * <p>
     * <b>为什么从自身包名推导，而不是写死一个字符串</b>：这里原本写的是
     * {@code "com.example."}（本工具从借来的代码复制过来时用的命名空间）。
     * 2026-10-09 把包名改成 {@code com.zyd.game.windowbench} 之后，这个字符串没有跟着改，
     * 于是"栈顶是 JDK 帧、调用方是我们自己"这条判定永远为假 ——
     * 表现是一条用例失败（{@code CliFailureTest.jdkInternalFailureFromOurCodeMustBeReportedAsHarnessBug}），
     * 而报错信息完全指向别处（提示文案分支走错了），看不出是"包名硬编码"。
     * 用 {@code CliFailure.class.getPackage().getName()} 就不会再有这个漂移。
     */
    private static final String HARNESS_PACKAGE_PREFIX = CliFailure.class.getPackage().getName();

    private static boolean isJdkFrame(StackTraceElement frame) {
        String className = frame.getClassName();
        return className.startsWith("java.") || className.startsWith("javax.")
                || className.startsWith("jdk.") || className.startsWith("sun.");
    }

    /**
     * {@code checkArgument} 的条件文本长这样：{@code 1 > 0}、{@code a < b}、{@code x == 3}。
     * 用来把"框架前置校验"与"压测端参数错误"区分开。
     */
    private static boolean looksLikeFrameworkPrecondition(String message) {
        if (message == null || message.isBlank() || message.length() > 80) {
            return false;
        }
        String trimmed = message.trim();
        return trimmed.matches("[\\w.\\[\\]()]+\\s*(>|<|>=|<=|==|!=)\\s*[\\w.\\[\\]()]+");
    }

    private static void printStack(PrintStream err, Throwable failure) {
        boolean full = Boolean.getBoolean(STACKTRACE_PROPERTY);
        StackTraceElement[] frames = failure.getStackTrace();
        if (frames.length == 0) {
            return;
        }
        err.println("  栈顶   :");
        int limit = full ? frames.length : Math.min(FRAME_LIMIT, frames.length);
        for (int i = 0; i < limit; i++) {
            err.println("      at " + frames[i]);
        }
        if (!full && frames.length > limit) {
            err.println("      … 还有 " + (frames.length - limit) + " 帧（完整栈: -D"
                    + STACKTRACE_PROPERTY + "=true）");
        }
    }

    private static String typeChain(Throwable failure) {
        StringBuilder sb = new StringBuilder();
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (sb.length() > 0) {
                sb.append(" ← ");
            }
            sb.append(t.getClass().getSimpleName());
            if (t.getCause() == t) {
                break;
            }
        }
        return sb.toString();
    }

    private static String describeMessage(Throwable failure) {
        String fallback = null;
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t.getMessage() != null && !t.getMessage().isBlank()) {
                fallback = t.getMessage();
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return fallback == null ? "(无消息)" : fallback;
    }

    private static Throwable deepest(Throwable failure) {
        Throwable current = failure;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }

    /**
     * 出错位置：优先报<b>压测端自己的那一帧</b>（JDK 内部帧对定位没帮助）。
     * <p>
     * 实测教训：{@code Arrays.copyOfRange} 越界时栈顶是 {@code java.util.Arrays.copyOfRange}，
     * 只看它根本不知道是自己的哪一行调错；报出下一帧 {@code SingleRunMain.run(SingleRunMain.java:94)}
     * 才能直接定位。
     */
    static String location(Throwable root, Throwable failure) {
        StackTraceElement[] frames = root.getStackTrace().length > 0
                ? root.getStackTrace()
                : failure.getStackTrace();
        if (frames.length == 0) {
            return "(无栈信息)";
        }
        for (StackTraceElement frame : frames) {
            if (!isJdkFrame(frame)) {
                return describe(frame);
            }
        }
        return describe(frames[0]) + "（全为 JDK 帧，栈顶即抛点）";
    }

    private static String describe(StackTraceElement frame) {
        return frame.getClassName() + "." + frame.getMethodName()
                + "(" + frame.getFileName() + ":" + frame.getLineNumber() + ")";
    }
}
