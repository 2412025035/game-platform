package com.zyd.game.windowbench;

import java.io.PrintStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * 控制台输出编码的统一入口：把 {@code System.out} / {@code System.err} 统一成 UTF-8。
 * <p>
 * 为什么需要它：JEP 400 只把 {@code file.encoding} 默认成 UTF-8，<b>控制台流</b>仍是平台编码
 * （Windows 中文环境下通常是 GBK）。于是同一个终端里会出现"子进程报告正常、启动器那几行乱码" ——
 * 因为 {@link ClasspathLauncher} 给子进程传了 {@code -Dstdout.encoding=UTF-8}，自己却没有。
 * 实测复现过：{@code [launcher] ģʽ = single}。
 *
 * <h2>默认 UTF-8，但允许环境覆盖</h2>
 * 统一成 UTF-8 是刻意的（与留底文件一致，避免"控制台和文件两种编码"）：
 * <ul>
 *   <li>文件侧本来就一律 UTF-8（{@code Files.writeString(..., UTF_8)}），没有"按环境变"的必要 ——
 *       留底要能被 diff、被别的工具读，跟着 locale 变只会更难用；</li>
 *   <li>控制台侧默认 UTF-8；环境要指定别的编码有两条件（见下），两条都不会被平台默认值误触发。</li>
 * </ul>
 * 重设时会打印一行说明（含覆盖办法）：乱码这个问题只要出现一次，就必须能自己诊断出来。
 *
 * <h2>为什么不直接看 {@code stdout.encoding}</h2>
 * 因为 JEP 400 会把 {@code stdout.encoding} 默认填成<b>平台编码</b>（实测：中文 Windows 上是
 * {@code GBK}，同时 {@code native.encoding=GBK}）。如果"属性存在就听它的"，那就等于"永远听平台编码"，
 * 根本统一不到 UTF-8 —— 第一版就是这么写的，实测 {@code APPLIED=GBK}，输出依旧乱码。
 * 所以只有<b>与平台默认不同</b>的声明才算"环境显式指定"：
 * <ol>
 *   <li>{@code -Dwindowbench.console.encoding=<编码名>} —— 本模块的显式覆盖，语义无歧义
 *       （在 GBK 终端里想看到正确中文就用它）；</li>
 *   <li>{@code stdout.encoding} / {@code stderr.encoding} 且<b>不等于</b> {@code native.encoding}
 *       —— 说明是外部环境特意设的，尊重它。</li>
 * </ol>
 * 两条都不满足 → 统一 UTF-8。
 *
 * <h2>何时调用</h2>
 * 每个 {@code main} 的第一件事。已经是对的编码时不做事（{@link PrintStream#charset()} 判断），
 * 所以被 {@link ClasspathLauncher} 以子进程启动时（那边已经传了 {@code -D}）不会有副作用。
 *
 * <h2>换流时为什么包装当前流</h2>
 * 不能用 {@code new FileOutputStream(FileDescriptor.out)} 直接绑原生 fd：那样会绕过当前
 * {@code System.out}/{@code System.err} 的外层包装（Surefire 的转发流、测试/日志捕获流等），
 * 在 forked JVM 里就是向 Surefire 的事件通道直写裸字节（{@code Corrupted channel}）。
 * 包装当前流（{@code new PrintStream(current, true, charset)}）让字节仍沿原委托链传递，
 * 只改变编码这一层。
 */
public final class ConsoleEncoding {

    /** 标准输出编码的系统属性名（JDK 18+ 官方支持的键）。 */
    public static final String STDOUT_PROPERTY = "stdout.encoding";

    /** 标准错误编码的系统属性名。 */
    public static final String STDERR_PROPERTY = "stderr.encoding";

    /**
     * 本模块的显式覆盖开关：{@code -Dwindowbench.console.encoding=GBK}。
     * <p>
     * 之所以要一个自己的键，而不是复用 {@code stdout.encoding}：后者被 JVM 默认填成平台编码，
     * 分不清"用户特意设的"和"JVM 填的默认值"（见类注释）。
     */
    public static final String EXPLICIT_PROPERTY = "windowbench.console.encoding";

    /** 平台默认编码的属性名（JDK 17+）。 */
    private static final String NATIVE_PROPERTY = "native.encoding";

    private ConsoleEncoding() {
    }

    /**
     * 把标准输出/标准错误统一成 UTF-8（环境显式指定时按环境）。
     *
     * @return 实际生效的标准输出编码（打印/留底用）
     */
    public static Charset apply() {
        Charset out = charsetFor(STDOUT_PROPERTY);
        Charset err = charsetFor(STDERR_PROPERTY);
        ensure(Stream.STDOUT, out);
        ensure(Stream.STDERR, err);
        return out;
    }

    private enum Stream {
        STDOUT, STDERR
    }

    private static void ensure(Stream stream, Charset charset) {
        PrintStream current = stream == Stream.STDOUT ? System.out : System.err;
        if (charset.equals(current.charset())) {
            return;
        }
        // 包装当前流，而不是直接绑定 FileDescriptor.out/err：直接写原生 fd 会绕过
        // 外层包装（Surefire 的 ForwardingPrintStream、测试/日志捕获流等），
        // 在 forked JVM 里会污染 Surefire 的事件通道。包装当前流则保持整条委托链不变。
        PrintStream replacement = new PrintStream(current, true, charset);
        if (stream == Stream.STDOUT) {
            System.setOut(replacement);
        } else {
            System.setErr(replacement);
        }
        // 说明写在重设之后，才不会被旧的编码写乱。只在实际改动时打印，
        // 避免每轮运行都刷一行无关的日志 —— 但这一行必须带"怎么改回去"。
        replacement.println("[编码] 标准" + (stream == Stream.STDOUT ? "输出" : "错误")
                + "已按 " + charset.name() + " 重设（本模块统一 UTF-8；"
                + "若当前终端用的是别的编码，用 -D" + EXPLICIT_PROPERTY + "=<编码名> 启动）");
    }

    /**
     * 解析该流应当使用的编码：显式覆盖 &gt; 与平台默认不同的声明 &gt; UTF-8。
     */
    private static Charset charsetFor(String streamProperty) {
        String explicit = System.getProperty(EXPLICIT_PROPERTY);
        if (explicit != null && !explicit.isBlank()) {
            return parse(explicit, EXPLICIT_PROPERTY);
        }
        String declared = System.getProperty(streamProperty);
        String nativeEncoding = System.getProperty(NATIVE_PROPERTY);
        if (declared != null && !declared.isBlank() && !declared.equalsIgnoreCase(nativeEncoding)) {
            // 与平台默认不同 → 可以判定是"外部环境特意设的"，尊重它。
            // 相等时不能当成显式声明（"不能"两字原本写成 HTML 加粗，行注释里不渲染）：
            // JEP 400 会把 native 填进 stdout.encoding，
            // 那样就等于永远听平台编码（第一版就是这么错的）。
            return parse(declared, streamProperty);
        }
        return StandardCharsets.UTF_8;
    }

    private static Charset parse(String name, String property) {
        try {
            return Charset.forName(name.trim());
        } catch (RuntimeException e) {
            // 直接写 stderr 而不是走日志：这一步发生在日志设施初始化之前
            // （BenchLog.init() 的编码就取自 System.out），此时还没有可用的 logger。
            System.err.println("[编码] -D" + property + "=" + name
                    + " 不是合法的编码名，改用 UTF-8（" + e.getMessage() + "）");
            return StandardCharsets.UTF_8;
        }
    }
}
