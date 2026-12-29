package com.zyd.game.windowbench.tools;

import com.zyd.game.windowbench.BenchLog;
import com.zyd.game.windowbench.ConsoleEncoding;
import com.zyd.game.windowbench.Report;
import com.zyd.game.windowbench.cli.SingleRunMain;

/**
 * <b>单次命令模式</b>的 IDE 入口 —— 点 Run 就跑一次基准，不用拼命令行。
 * <p>
 * 这是两个模式之一；另一个是 {@link RunScenario}（场景编排模式）。
 * 本类只是把命令行参数写成代码里的常量，然后转发给 {@link SingleRunMain} ——
 * 于是 IDE 与命令行走的是同一份逻辑，不会出现"IDE 跑出来和命令行不一样"。
 *
 * <h2>怎么用</h2>
 * <ol>
 *   <li>改下面的 {@link #ARGS}（一个字符串数组，元素就是命令行的参数）；</li>
 *   <li>点 Run / Debug。</li>
 * </ol>
 * 结果同样会留底到 {@code platform-results/}，与命令行运行完全一致。
 *
 * <h2>classpath 要求</h2>
 * 本类是<b>进程内</b>执行，运行它的 classpath 必须包含本模块的依赖
 * （{@code 上游基础框架工程}、{@code 业务服工程}、{@code slf4j}）。
 * <b>IDE 里点运行会自动满足</b>；命令行请用
 * {@code ClasspathLauncher single <子命令> ...}（启动器会自己装配）。
 */
public final class RunSingle {

    // ======================================================================
    // 改这里 ↓（元素就是命令行参数，命令名放第一个）
    // ======================================================================

    /**
     * 要执行的命令与参数。
     * <p>
     * 示例（把不需要的注释掉、留一条即可）：
     * <pre>
     *   {"sweep", "--io=10"}                                        // 量框架本身
     *   {"sweep", "--profile=CRITICAL",
     *    "--adapterClass=com.example.MyActorLoad",
     *    "--actors=2000", "--messages=200000"}                      // 真实业务负载
     *   {"single", "--window=256", "--io=10", "--cpu=500", "--cpuPercent=30"}
     *   {"moduleGate", "--window=512", "--permits=1,4,16,64,0"}
     *   {"calibrate", "--targetQps=20000"}
     *   {"discover", "--package=com.example.mainserver.zz"}
     * </pre>
     */
    private static final String[] ARGS = {
            "sweep",
            "--profile=CRITICAL",
            "--adapterClass=com.example.MyActorLoad",
            "--windows=64,128,256,512",
            "--actors=2000",
            "--messages=200000"
    };

    // ======================================================================
    // 改这里 ↑
    // ======================================================================

    private RunSingle() {
    }

    public static void main(String[] args) {
        // 与其它入口一致：先统一控制台编码、再装日志（IDE 点 Run 时也走这条路）。
        ConsoleEncoding.apply();
        BenchLog.init();
        String[] effective = args.length > 0 ? args : ARGS;
        Report.line("单次命令模式: " + String.join(" ", effective));
        Report.blank();
        SingleRunMain.main(effective);
    }
}
