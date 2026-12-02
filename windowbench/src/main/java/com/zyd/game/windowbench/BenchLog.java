package com.zyd.game.windowbench;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AsyncAppender;
import org.apache.logging.log4j.core.appender.ConsoleAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.builder.api.AppenderComponentBuilder;
import org.apache.logging.log4j.core.config.builder.api.ConfigurationBuilder;
import org.apache.logging.log4j.core.config.builder.api.ConfigurationBuilderFactory;
import org.apache.logging.log4j.core.config.builder.api.LayoutComponentBuilder;
import org.apache.logging.log4j.core.config.builder.impl.BuiltConfiguration;

import java.nio.charset.Charset;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 压测工程的诊断日志出口：log4j2 + <b>异步</b> appender。
 *
 * <h2>它管什么、不管什么</h2>
 * 它只管<b>诊断信息</b>：进度、classpath 装配、降级提示、失败原因、内部决策。
 * <b>报告正文</b>（表格、结论、用法说明 —— 也就是人要读、要留底的那部分）走 {@link Report}，
 * 不走日志：日志框架会给每行加上时间/级别/线程前缀，把表格和结论变成一堆看不出结构的东西。
 * 判据很简单：<b>这一行是"给你看的结论"还是"给我排查的线索"</b>。
 *
 * <h2>为什么是异步</h2>
 * 日志 I/O 会占时间和磁盘。压测里最忌讳"被测路径上做同步 I/O" ——
 * 那测出来的是"压测端写日志有多慢"。所以配置成 {@code AsyncAppender(blocking=false)}：
 * 队列满时<b>丢弃并计数</b>，绝不阻塞产生日志的那条线程。
 * 丢弃是有代价的（少了几条日志），所以 {@link #init()} 会把最终配置打印出来，不让人误以为"日志是全的"。
 *
 * <h2>为什么不用 SLF4J</h2>
 * 本模块 classpath 上同时存在多个 SLF4J 绑定（logback / slf4j-simple / log4j-slf4j2-impl …），
 * 走门面等于"日志去哪由装配顺序决定"。这里直接用 log4j2 API + 程序化配置，行为是确定的，
 * 也不需要额外的配置文件（配置就在代码里，随代码一起评审）。
 *
 * <h2>用法</h2>
 * <pre>{@code
 * private static final Logger LOG = BenchLog.of(SingleRunMain.class);
 * ...
 * LOG.info("classpath 命中缓存（{} 个条目）", count);
 * }</pre>
 * 入口类第一件事调 {@link #init()}（幂等）。
 * <p>
 * 注意调用顺序：必须在 {@link ConsoleEncoding#apply()} <b>之后</b>。原因见 {@link #init()}。
 */
public final class BenchLog {

    /** 配置名，便于在日志系统里辨认。 */
    private static final String CONFIG_NAME = "windowbench";

    /** 日志格式：时间 + 级别 + 线程 + 消息。不带类名 —— 压测日志的排查对象往往是"哪条线程/哪个阶段"。 */
    private static final String PATTERN = "%d{HH:mm:ss.SSS} %-5level [%t] %msg%n";

    /**
     * 关停时最多等多少毫秒把队列里的事件写完。
     * <p>
     * {@code AsyncAppender} 的默认值是 0，含义是"不等"，于是一压测结束就退出 JVM 时，
     * 最后几条日志可能压根没落盘 —— 现象是"我明明记了日志，report.txt 里没有"。
     * 3 秒是留底完整性与退出速度的折中（正常情况下队列早就是空的，等不到这么久）。
     */
    private static final long SHUTDOWN_WAIT_MS = 3_000L;

    /** 初始化结果：异步 appender 实例（null 表示没起来，行为退化为同步/默认）。 */
    private static volatile AsyncAppender asyncAppender;

    /** 是否已经初始化过（幂等）。 */
    private static volatile boolean initialized;

    private BenchLog() {
    }

    /**
     * 取某个类的 logger。
     */
    public static Logger of(Class<?> owner) {
        return LogManager.getLogger(owner);
    }

    /**
     * 初始化日志：程序化配置一个"控制台 + 异步"的 root logger。
     * <p>
     * 幂等：重复调用只做一次。配置失败不抛异常（日志设施起不来不该让压测跑不了），
     * 但会把原因打到标准错误，并且 {@link #isAsync()} 会是 false —— 这一点必须可见，
     * 否则"以为在异步记日志、其实在同步写盘"会让测量结果被悄悄污染。
     *
     * <p>
     * <b>两个必须做对的地方</b>：
     * <ol>
     *   <li><b>{@code follow=true}</b>：{@link RunRecorder#start} 会把 {@code System.out} 换成
     *       "控制台 + report.txt" 的双写流。若不跟随替换，日志就只到控制台、<b>不进 report.txt</b> ——
     *       留底从此不再是"完整输出"，复盘时能看到的内容取决于用什么方式打印，那是没法解释的差异。</li>
     *   <li><b>编码取当前 {@code System.out} 的 charset</b>：log4j2 默认用平台默认编码（JDK 18+ 是 UTF-8），
     *       而 {@link ConsoleEncoding} 可能按环境把控制台设成别的编码（{@code -Dwindowbench.console.encoding=GBK}）。
     *       两者不一致时，日志的中文会与报告的中文用不同编码写同一个终端 —— 必然有一边是乱码。
     *       所以要在 {@code ConsoleEncoding.apply()} <b>之后</b>初始化，并且把编码显式传给 layout。</li>
     * </ol>
     */
    private static final ReentrantLock INIT_LOCK = new ReentrantLock();

    public static void init() {
        INIT_LOCK.lock();
        try {
            if (initialized) {
                return;
            }
            initialized = true;
            try {
                Charset consoleCharset = System.out.charset();
                ConfigurationBuilder<BuiltConfiguration> builder = ConfigurationBuilderFactory.newConfigurationBuilder();
                builder.setConfigurationName(CONFIG_NAME);
                builder.setStatusLevel(Level.WARN);

                LayoutComponentBuilder layout = builder.newLayout("PatternLayout")
                        .addAttribute("pattern", PATTERN)
                        .addAttribute("charset", consoleCharset);
                AppenderComponentBuilder console = builder.newAppender("console", "Console")
                        .addAttribute("target", ConsoleAppender.Target.SYSTEM_OUT)
                        .addAttribute("follow", true)
                        .add(layout);

                // blocking=false：队列满时丢弃而不是等 —— 绝不让日志阻塞产生日志的线程（可能是被测路径）。
                AppenderComponentBuilder async = builder.newAppender("async", "Async")
                        .addAttribute("blocking", false)
                        .addAttribute("ignoreExceptions", true)
                        .addAttribute("shutdownTimeout", SHUTDOWN_WAIT_MS)
                        // AsyncAppender 的不是"子 appender"而是"引用"：用 AppenderRef 组件指向上面那个
                        // console（AppenderComponentBuilder 没有接受 AppenderRef 的 add 重载，必须走
                        // ComponentBuilder#addComponent）。
                        .addComponent(builder.newAppenderRef("console"));
                builder.add(console);
                builder.add(async);
                builder.add(builder.newRootLogger(Level.INFO).add(builder.newAppenderRef("async")));

                // 用 reconfigure 而不是 initialize（2026-09-21 修，实测踩到）：
                // log4j2 只要被<b>任何一次</b> LogManager.getLogger 调用过就会自动配置一次，
                // 之后仅调 initialize 不足以保证我们这份配置生效 —— 现象是
                // getAppender("async") 拿不到 AsyncAppender，于是 isAsync() 变 false，
                // 但<b>没有任何报错</b>：压测照跑，只是日志变成同步的，
                // 把日志 I/O 时间算进了被测路径（正是 BenchLogTest 要防的那件事）。
                // 触发条件很常见：入口类自己带一个 `static final Logger = BenchLog.of(...)` 字段
                // （类初始化发生在 main 之前），GenerateAdapterSkeleton 就是这个形状。
                // reconfigure 的语义就是"立刻用这份配置替换现有配置"，与是否已自动配置无关。
                var configuration = builder.build();
                Configurator.reconfigure(configuration);
                Object appender = ((LoggerContext) LogManager.getContext(false)).getConfiguration()
                        .getAppender("async");
                asyncAppender = appender instanceof AsyncAppender ? (AsyncAppender) appender : null;
            } catch (RuntimeException | LinkageError e) {
                asyncAppender = null;
                // 用标准错误：此时日志设施正好是坏的那个，不能再依赖它。
                System.err.println("[日志] 初始化 log4j2 异步 appender 失败，降级为默认日志行为: "
                        + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        } finally {
            INIT_LOCK.unlock();
        }
    }

    /**
     * 异步 appender 是否生效（写进运行留底，避免"以为异步"）。
     */
    public static boolean isAsync() {
        return asyncAppender != null;
    }

    /**
     * 等异步队列排空（最多 {@code timeoutMs} 毫秒）。
     * <p>
     * 为什么需要它：{@link RunRecorder} 在收尾时才写 HTML 报告，并且要在那之前让日志先落到
     * {@code report.txt} —— 否则日志会出现在"留底目录"这类收尾行<b>之后</b>，或者干脆随 JVM 退出丢掉。
     *
     * @return true 表示队列已空（日志已全部交给控制台 appender；不代表已 fsync）
     */
    public static boolean drain(long timeoutMs) {
        AsyncAppender appender = asyncAppender;
        if (appender == null) {
            return true;
        }
        long deadline = System.nanoTime() + Math.max(0L, timeoutMs) * 1_000_000L;
        while (true) {
            try {
                if (appender.getQueueSize() == 0) {
                    return true;
                }
                if (System.nanoTime() >= deadline) {
                    return false;
                }
                Thread.sleep(2L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /**
     * 一行说明，进留底/HTML 报告用。
     */
    public static String describe() {
        return "log4j2（" + (isAsync() ? "异步 AsyncAppender(blocking=false)" : "同步/未接管") + "）";
    }
}
