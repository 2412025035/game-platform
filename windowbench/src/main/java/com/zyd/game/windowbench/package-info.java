/**
 * 三个运行模式共用的通用层：一次窗口测量的模型与执行、结果留底、报告出口、classpath 装配。
 *
 * <h2>定位</h2>
 * <p>
 * 本包是模块的<b>公共底座</b>：{@code cli}、{@code fleet}、{@code client}、{@code scenario}、
 * {@code tools} 都依赖它，而它自己只碰 JDK、{@code actor} 与 {@code load} 的 SPI。
 * 反向依赖只有两处、都在入口级别：{@link com.zyd.game.windowbench.ClasspathLauncher}
 * 拉起 {@code cli} 的两个入口类，{@link com.zyd.game.windowbench.BenchRunner} 用
 * {@code load.LoadSource} 灌负载。这两处不要再长 —— 一旦本包开始认识 {@code fleet} 或
 * {@code client}，「进程内、不连服务器」的两个模式就会被拖上传输栈，
 * 那时它们再也不能脱离网络跑用例。
 *
 * <h2>两条输出通道，不要混</h2>
 * <ul>
 *   <li>{@link com.zyd.game.windowbench.Report}：报告正文（给使用者看的结论、表格、用法说明）；</li>
 *   <li>{@link com.zyd.game.windowbench.BenchLog}：诊断日志（给排查用的线索，log4j2 异步 appender）。</li>
 * </ul>
 * <p>
 * 判据是「这一行是给你看的结论，还是给我排查的线索」。结论走 {@code System.out} 会让
 * 时间与级别前缀混进表格，还会掺进与会话无关的噪音（例如 classpath 命中缓存）。
 * 留底文件一律显式 UTF-8（{@link java.nio.charset.StandardCharsets#UTF_8}），不随环境变，
 * 否则留底没法 diff、也没法跨工具读。
 *
 * <h2>并发约定</h2>
 * <p>
 * 共享可变静态状态只有三处，都是刻意的进程级单例：
 * {@link com.zyd.game.windowbench.BenchDriverEntry} 的驱动入口（{@code volatile} 发布）、
 * {@link com.zyd.game.windowbench.BenchLog} 的异步 appender（{@code synchronized} 初始化，
 * 之后只读）、{@link com.zyd.game.windowbench.ConsoleEncoding} 的控制台流编码（重复调用幂等）。
 * 其余类型是不可变值对象或无状态工具。
 * <p>
 * <b>边界</b>：{@link com.zyd.game.windowbench.BenchExecutor} 在调用线程上同步等待 fork 出的子进程，
 * 且同一个输出目录不能被并发复用 —— 它按「一次运行一个目录」写 meta / report / results.tsv，
 * 并发进来会互相覆盖。要并发跑多个窗口，就各给一个目录。
 */
package com.zyd.game.windowbench;
