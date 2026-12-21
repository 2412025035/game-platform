package com.zyd.game.engine.demo;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.demo.metrics.RateLoggingMetrics;
import com.zyd.game.engine.transport.AbstractTransportEngine;

import java.io.File;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * <b>单独起一个引擎进程</b>的入口 —— 我加它是为了让"压测端与被测端分进程 / 分机器"成为可能。
 *
 * <h2>我为什么需要它</h2>
 * 自有引擎基准 {@code windowbench/tools/RunOwnEngineBaseline} 默认把被测引擎起在<b>自己的 JVM 里</b>
 * （{@code new GameServerEngine(); engine.start()}），于是压测线程与被测线程
 * <b>抢同一批 CPU、共享同一个堆</b> —— 高连接档下"客户端饱和"与"服务端饱和"分不开，
 * 而那正是我当时最想回答的问题。而 {@code game-platform/} 里此前<b>没有任何 main 能起引擎</b>
 * （engine-demo 里只有 admin 客户端），所以那条路根本走不通 —— 我不是"顺手补个入口"，
 * 是不补它就没法把两边的 CPU 分开。
 * <p>
 * 有了本类：B 机跑本类，A 机跑
 * {@code RunOwnEngineBaseline --engine=external --host=<B> --port=<p>}。
 * 只有一台机器时我也用它（两个 JVM，各自堆、各自线程），但那样<b>网络仍是回环</b>，
 * 广域网的代价测不到 —— 这一点我写进了使用手册的"已知边界"，免得数字被误用。
 *
 * <h2>用法</h2>
 * <pre>
 * java -cp &lt;engine + engine-demo + 依赖&gt; com.zyd.game.engine.demo.RunEngine [--seconds=N] [--metrics]
 * </pre>
 * <p>
 * <b>{@code --metrics} 为什么默认关闭</b>：{@code EngineMetrics} 未注册时引擎侧是 {@code NOOP}，
 * 热路径上没有任何计数器、探针与分支判断 —— 这正是"默认配置下基线与改造前逐字节可比"的前提
 * （帧压缩 T1 的验收就是在这个前提下做的）。样例若自己注册，等于一 import 就改变了引擎的
 * 默认行为与开销，那"未开启指标时的基线"就再也复现不出来。所以注册权留给启动参数。
 * 引擎的配置与 proto 资源路径来自系统属性（与启动脚本一致，见 {@link SystemPropertyKeys}）。
 * 本类为开发场景补了一组默认值（<b>显式 -D 永远优先</b>，见 {@link #applyDevDefaults()}）：
 * <pre>
 * -Dcom.zyd.game.engine.configPath=classpath:config/            # engine 模块自带的 5 个默认 yaml
 * -Dcom.zyd.game.engine.workspaceConfigPath=target/run-engine/workspace.yaml
 * -Dcom.zyd.game.engine.protoDescSetPath=&lt;仓库&gt;/proto
 * -Dcom.zyd.game.engine.protoMappingPath=&lt;仓库&gt;/proto
 * </pre>
 * proto 的默认值只在能从当前目录向上找到仓库 {@code proto/} 时生效；找不到时保持缺失，
 * 引擎照旧在启动期失败并指名缺哪个键（见 engine 模块文档 §八·8）—— 本类不猜一个不存在的路径。
 *
 * <h2>我让它做什么 / 不做什么</h2>
 * <ul>
 * <li><b>做</b>：{@code new GameServerEngine()} → {@code start()} → 打印每个传输引擎<b>实际</b>绑到的
 * 端口（配置里写 {@code 0} 时只有 {@code getBoundPort()} 能回答）→ 阻塞，直到 Ctrl+C
 * （shutdown hook 里优雅关闭并等待终止）或 {@code --seconds} 到点。</li>
 * <li><b>不做</b>：我不让它写配置、改系统属性、生成 proto 测试样例 —— 那些是"启动引擎的一方"的责任。
 * 我这样切是因为：一旦让压测端替引擎决定前提，"引擎侧的前提"就变成了压测端的私货，
 * 报告里的数字也就没有明确的适用前提了。</li>
 * </ul>
 *
 * <h2>为什么这里直写 {@code System.out}（我确认过不是漏改）</h2>
 * 本类有三条<b>给脚本解析的</b>输出，属于仓库约定的例外之一（协议/数据通道）：
 * <ul>
 * <li>{@code [RunEngine] READY <引擎类名>=<端口>} —— 压测端/脚本靠它拿到"引擎到底绑在哪个端口"，
 * 而框架日志走 appender（生产里可能落文件），脚本不能依赖它；</li>
 * <li>启动前那几行"配置来源" —— 发生在日志设施可用<b>之前</b>（{@code GameServerEngine.start()}
 * 里的 {@code LOGGING} 阶段才建日志器），这时没有任何日志出口可用。</li>
 * <li>{@code [RunEngine] 指标：...} —— 回答"这次到底注册没注册"。它若只体现在日志里，
 * 一旦 appender 落到文件（生产默认）就看不见了，而"以为开了指标其实没开"比没开更糟：
 * 那时看到的每个数都来自一个不存在的采集器。</li>
 * </ul>
 * 其余信息（监听地址、启动失败堆栈）我仍然交给引擎自己的日志出口。
 *
 * <h2>并发约定</h2>
 * 单线程 main：启动 → 打印 → 等在 {@link CountDownLatch} 上；关闭只发生在 shutdown hook 线程里
 * （{@code GameServerEngine.shutdown()} 自身幂等，重复调用无副作用）。本类不持有可变共享状态。
 */
public final class RunEngine {

    /**
     * 给脚本解析的就绪行前缀。我把它写成常量而不是散在代码里：改动它等于改协议
     * （压测端与部署脚本都按这一行抓端口），所以要让它显眼、只有一个出处。
     */
    static final String READY_PREFIX = "[RunEngine] READY ";

    private RunEngine() {
    }

    /**
     * 启动入口。
     * <p>
     * 我只接受 {@code --seconds=<n>}（0 或缺省 = 一直跑，等 Ctrl+C）、{@code --metrics}
     * （注册样例指标实现，缺省<b>不</b>注册）与 {@code --help}：
     * 其余参数一律报错退出，而不是"忽略不认识的参数"—— 后者会让"我明明传了 --port"
     * 变成一次静默的空跑，而本类的全部价值就是"引擎真的按你说的起了"。
     *
     * @param args 命令行参数
     */
    public static void main(String[] args) throws Exception {
        Options options = parseArgs(args);
        final int seconds = options.seconds();
        applyDevDefaults();
        printConfigSources();

        GameServerEngine engine = new GameServerEngine();
        // 我在这里注册而不是在 RateLoggingMetrics 里自注册：一个"一 import 就改变引擎行为"的样例
        // 不是样例，是陷阱 —— 它会让"默认配置下的基线"无法复现。注册权归启动方（见类 javadoc）。
        final RateLoggingMetrics metrics = options.metrics() ? new RateLoggingMetrics() : null;
        if (metrics != null) {
            engine.setMetrics(metrics);
        }
        engine.start();
        if (!engine.isRunning()) {
            // 我在这里显式统一处理启动失败：否则调用方会以为"引擎在跑、只是连不上"，跑去查网络 ——
            // 我踩过同一形状的坑（日志绑定缺失，失败原因被 NOP logger 吞掉），所以宁可多打一行。
            System.err.println("[RunEngine] 引擎启动失败（见上方日志）：本次不监听任何端口，退出码 1。");
            System.exit(1);
        }
        for (AbstractTransportEngine transport : engine.getTransportManager().getTransportEngines()) {
            System.out.println(READY_PREFIX + transport.getClass().getSimpleName() + "="
                    + transport.getBoundPort());
        }
        if (metrics != null) {
            // 在 start() 之后才起打印线程：否则第一个窗口里引擎还没跑起来，第一行必然是空窗口 ——
            // 那种"全 0"行只会让人以为指标没接上。
            metrics.start();
            System.out.println("[RunEngine] 指标：已注册 RateLoggingMetrics（每秒一行 [metrics] 日志）。");
        }
        System.out.println("[RunEngine] 引擎已启动（配置目录见上方）。Ctrl+C 优雅关闭"
                + (seconds > 0 ? "；--seconds=" + seconds + " 到点也会自行关闭。" : "。"));

        if (seconds > 0) {
            Thread.sleep(TimeUnit.SECONDS.toMillis(seconds));
            System.out.println("[RunEngine] --seconds=" + seconds + " 到点，主动优雅关闭…");
            engine.shutdown();
            if (metrics != null) {
                metrics.close();
            }
            System.out.println("[RunEngine] 引擎已终止：" + engine.awaitServerShutdown(30, TimeUnit.SECONDS));
            return;
        }

        // 一直跑：等 Ctrl+C。我用闩而不是靠"非 daemon 线程还活着"，是为了让"什么时候退出"是显式的 ——
        // 靠线程存活判断时，任何一处忘了停的线程都会让进程永远不退，而那种问题只能靠 kill -9 收场。
        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("[RunEngine] 收到关闭信号，优雅关闭引擎…");
            engine.shutdown();
            if (metrics != null) {
                metrics.close();
            }
            boolean terminated;
            try {
                terminated = engine.awaitServerShutdown(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                // 我恢复中断标志：shutdown hook 里被中断说明 JVM 正在强退，
                // 吞掉它会让"没关干净"这件事没有任何痕迹（与 engine 内部关闭路径同一条约定）。
                Thread.currentThread().interrupt();
                System.err.println("[RunEngine] 等待引擎终止时被中断：" + e);
                terminated = false;
            }
            System.out.println("[RunEngine] 引擎已终止：" + terminated);
            stopped.countDown();
        }, "run-engine-shutdown"));
        stopped.await();
    }

    private static void printConfigSources() {
        System.out.println("[RunEngine] 配置来源（显式 -D 优先，未配的用下方开发默认值）：");
        printProperty(SystemPropertyKeys.CONFIG_PATH);
        printProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
        printProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
        printProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);
    }

    /**
     * 开发场景的默认值：<b>只补空值，不覆盖显式 -D</b>。
     * <p>
     * 配置目录默认指向 {@code classpath:config/}（engine 模块自带的 5 个 yaml，经
     * {@code YamlHelper} 的 classpath 支持从 classpath 读）；工作区落到 {@code target/run-engine/}，
     * 让 {@code pid.txt/port.txt} 不污染仓库根。proto 两个键指向仓库 {@code proto/}，
     * 但<b>只在真的找到它时</b>才设：猜一个不存在的路径只会把启动失败改成"扫到空目录、
     * 发消息时才报 type not exist"，比缺键更难查。
     * <p>
     * 生产/部署方仍应显式给全部 4 个 -D（见 dev-run 脚本与 user-guide），这里的默认值只是
     * "源码树里零参数能起"。
     */
    static void applyDevDefaults() {
        setIfBlank(SystemPropertyKeys.CONFIG_PATH, "classpath:config/");
        setIfBlank(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                new File("target/run-engine/workspace.yaml").getPath());
        String protoRoot = findProtoRoot();
        if (protoRoot != null) {
            setIfBlank(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, protoRoot);
            setIfBlank(SystemPropertyKeys.PROTO_MAPPING_PATH, protoRoot);
        }
    }

    private static void setIfBlank(String key, String value) {
        String current = System.getProperty(key);
        if (current == null || current.isBlank()) {
            System.setProperty(key, value);
        }
    }

    /**
     * 从当前目录向上找仓库根的 {@code proto/}（自有协议的单一出处）。
     * <p>
     * 找不到返回 {@code null}：由调用方决定是否保持缺失，本方法不猜一个不存在的路径。
     */
    private static String findProtoRoot() {
        for (File dir = new File("").getAbsoluteFile(); dir != null; dir = dir.getParentFile()) {
            File proto = new File(dir, "proto");
            if (proto.isDirectory()) {
                return proto.getAbsolutePath();
            }
        }
        return null;
    }

    private static void printProperty(String key) {
        String value = System.getProperty(key);
        System.out.println("[RunEngine]   " + key + "="
                + (value == null || value.isBlank() ? "<未配>" : value));
    }

    private static Options parseArgs(String[] args) {
        int seconds = 0;
        boolean metrics = false;
        for (String arg : args) {
            if ("--help".equals(arg)) {
                System.out.println("用法：RunEngine [--seconds=<n>] [--metrics]");
                System.out.println("  --seconds=<n>  跑满 n 秒后自行优雅关闭（0 或缺省 = 一直跑，等 Ctrl+C）");
                System.out.println("  --metrics      注册 RateLoggingMetrics，每秒打印一行 [metrics] 速率与压缩比"
                        + "（缺省不注册，保持默认零开销）");
                System.out.println("引擎配置与 proto 资源路径由系统属性提供，见本类 javadoc。");
                System.exit(0);
            }
            if ("--metrics".equals(arg)) {
                metrics = true;
                continue;
            }
            if (!arg.startsWith("--seconds=")) {
                throw new IllegalArgumentException("只支持 --seconds=<n>、--metrics 或 --help，收到：" + arg);
            }
            seconds = Integer.parseInt(arg.substring("--seconds=".length()).trim());
            if (seconds < 0) {
                throw new IllegalArgumentException("--seconds 不能为负：" + seconds);
            }
        }
        return new Options(seconds, metrics);
    }

    /**
     * 命令行解析结果。
     * <p>
     * 我用一个 record 而不是两个"输出参数"或一个可变的小对象：解析完就不可变，
     * {@code main} 里后续两个分支（定时关闭 / 等 Ctrl+C）读到的是同一份值，不会有人在中途改它。
     *
     * @param seconds 跑满多少秒后自行优雅关闭（{@code 0} = 一直跑，等 Ctrl+C）
     * @param metrics 是否注册样例指标实现
     */
    private record Options(int seconds, boolean metrics) {
    }
}
