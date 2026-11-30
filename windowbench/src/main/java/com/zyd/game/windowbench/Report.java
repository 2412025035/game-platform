package com.zyd.game.windowbench;

import java.io.PrintStream;

/**
 * 报告正文的输出出口：<b>全模块唯一允许写标准输出的地方</b>。
 *
 * <h2>它和日志（{@link BenchLog}）的区别</h2>
 * <table border="1">
 *   <caption>两条输出通道</caption>
 *   <tr><th></th><th>Report（本类）</th><th>BenchLog</th></tr>
 *   <tr><td>内容</td><td>表格、结论、用法说明 —— 人要读、要留底的东西</td>
 *       <td>进度、装配、降级提示、失败原因 —— 排查线索</td></tr>
 *   <tr><td>格式</td><td>不加任何前缀（表格要对齐、结论要能直接贴进文档）</td>
 *       <td>时间/级别/线程前缀（可用日志工具过滤）</td></tr>
 *   <tr><td>去向</td><td>控制台 + 本次运行的 {@code report.txt}（由 {@link RunRecorder} 的 tee 同步）</td>
 *       <td>控制台（异步 appender），可按级别开关</td></tr>
 * </table>
 * 为什么必须分开：把表格写入日志框架，每行都会带上时间戳与级别，报告立刻变得没法读、没法 diff；
 * 反过来，把诊断信息混进报告正文，结论里就会掺进"classpath 命中缓存"这类与会话无关的噪音。
 * 判据就是一句话：<b>这一行是"给你看的结论"，还是"给我排查的线索"</b>。
 *
 * <h2>为什么仍然落在 System.out 上</h2>
 * 因为 {@link RunRecorder} 的做法是"把 stdout 换成双写流（控制台 + report.txt）"，
 * 这样报告正文与子进程透传的输出会一起进留底，<b>不需要在每个打印点埋点</b>。
 * 所以这里是<b>有意</b>保留的唯一出口，并且是显式的：想改去向（换文件、加颜色、加 HTML）只改这一处。
 */
public final class Report {

    private Report() {
    }

    /**
     * 输出一行报告正文（自动换行）。
     */
    public static void line(String text) {
        out().println(text);
    }

    /**
     * 输出一段报告正文（原样写出，不额外换行；文本里自带换行时用它拼多行块）。
     */
    public static void block(String text) {
        out().print(text == null ? "" : text);
    }

    /**
     * 输出空行（分隔段落）。
     */
    public static void blank() {
        out().println();
    }

    /**
     * 当前报告出口的流对象。
     * <p>
     * 给"本身就是报告生成器、但需要自己格式化（{@code printf}）"的代码用，例如
     * {@link com.zyd.game.windowbench.discovery.ModuleScanner#discover}。
     * 存在的理由与 {@link #out()} 相同：让"谁在往标准输出写"这件事只有一处答案 ——
     * 直接写 {@code System.out} 的调用点会绕过这一层，改去向时就会漏。
     * <p>
     * 不要拿它写诊断日志：那些走 {@link BenchLog}（异步、带时间/级别前缀）。
     */
    public static PrintStream stream() {
        return out();
    }

    /**
     * 当前报告出口。写成方法而不是缓存字段：{@link RunRecorder#start} 会替换 System.out，
     * 若缓存下来就会一直写到替换前的流（留底因此丢内容）。
     */
    private static PrintStream out() {
        return System.out;
    }
}
