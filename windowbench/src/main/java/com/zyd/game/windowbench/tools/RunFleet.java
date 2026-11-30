package com.zyd.game.windowbench.tools;

import com.zyd.game.windowbench.cli.FleetMain;

/**
 * <b>舰队压测</b>的 IDE 入口 —— 在 IDE 里点 Run 就能压一轮，不用记命令行。
 * <p>
 * 这是三套模式里的第三套，也是最终要回答"整服能承载多少玩家"的那一套：
 * <table border="1">
 *   <caption>三套模式与它们的 IDE 入口</caption>
 *   <tr><th>模式</th><th>IDE 入口</th><th>是否连游戏服</th><th>回答的问题</th></tr>
 *   <tr><td>单次命令</td><td>{@link RunSingle}</td><td>否</td>
 *       <td>进程内 Actor 框架在某个窗口下能跑多少（模块级）</td></tr>
 *   <tr><td>场景编排</td><td>{@link RunScenario}</td><td>否</td>
 *       <td>多个窗口测试按顺序串联 + 断言（模块级回归）</td></tr>
 *   <tr><td><b>舰队压测</b></td><td>本类</td><td><b>是</b></td>
 *       <td><b>整服能承载多少玩家</b>（连服、登录、跑业务脚本）</td></tr>
 * </table>
 *
 * <h2>怎么用</h2>
 * <ol>
 *   <li>改下面的 {@link #ARGS}：指向真实游戏服（或留着 {@code --dry-run} 先看计划）；</li>
 *   <li>点 Run / Debug。</li>
 * </ol>
 * 参数语义与 {@link FleetMain} 完全一致（本类只是把参数写成代码常量再转发）。
 * 配置默认来自 {@code src/main/resources/windowbench/fleet.xml}，改了不用重新编译。
 *
 * <h2>建议的压测顺序</h2>
 * <ol>
 *   <li>{@code --dry-run}：只校验配置，确认"要压什么"没写错；</li>
 *   <li>{@code --players=50 --duration=30}：小规模打通，确认能登录、脚本不报错；</li>
 *   <li>{@code --players=200 --stagger=5}：慢启动量稳态；</li>
 *   <li>逐步加倍玩家数，找出第一个 {@code DEGRADED} 的档位；它前的一档就是安全承载量。</li>
 * </ol>
 *
 * <h2>classpath 要求</h2>
 * 本类是进程内执行，需要本模块的全部依赖（Netty、协议层 com.zyd.game:proto、protobuf-java 3.10.0、
 * engine 等）。<b>IDE 里点运行会自动带上</b>；命令行请用
 * {@code ClasspathLauncher} 或 {@link FleetMain} 并自行拼好依赖。
 */
public final class RunFleet {

    // ======================================================================
    // 改这里 ↓
    // ======================================================================

    /**
     * 传给 {@link FleetMain} 的参数。
     * <p>
     * 默认值是"对着替身服务器演练"的配置，直接跑不会打到真实服。接真实服时把
     * {@code --host/--port/--path} 换掉，并按需要调玩家数。
     * <p>
     * 常用片段：
     * <ul>
     *   <li>{@code "--dry-run"} —— 只打印计划，不连服务器（先跑这个）；</li>
     *   <li>{@code "--list-scripts"} —— 列出可用脚本；</li>
     *   <li>{@code "--players=200", "--stagger=5", "--duration=30"} —— 200 玩家慢启动 30 秒；</li>
     *   <li>{@code "--stagger=0"} —— 登录风暴模式，专量连接与登录峰值；</li>
     *   <li>{@code "--script=idle"} —— 只挂在线，量连接承载量；</li>
     *   <li>{@code "--host=10.0.0.5", "--port=9100", "--zone=1001"} —— 指向真实服。</li>
     * </ul>
     */
    private static final String[] ARGS = {
            "--dry-run",
    };

    // ======================================================================
    // 改这里 ↑
    // ======================================================================

    private RunFleet() {
    }

    public static void main(String[] args) throws Exception {
        FleetMain.main(args.length > 0 ? args : ARGS);
    }
}
