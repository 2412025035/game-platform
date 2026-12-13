package com.zyd.game.windowbench;

import java.util.Map;

/**
 * 从选项表构造 {@link BenchPlan}（命令行与场景编排共用同一套键名与默认值）。
 * <p>
 * 单独成类的原因与 {@link Options} 相同：CLI 与编排器若各写一份默认值，
 * 会出现"同一份负载参数在两种入口下结果不同"这种最难查的偏差。
 */
public final class PlanFactory {

    private PlanFactory() {
    }

    /**
     * 按选项与窗口构造计划。
     * <p>
     * 副作用（有意保留）：会把 {@code classpath} 选项转成系统属性 ——
     * 子进程是独立 JVM，只能靠命令行把追加 classpath 带过去，而系统属性正是
     * {@link BenchExecutor#childClasspath} 读取的来源。
     *
     * @param options 选项表（键名同命令行，不带 {@code --}）
     * @param window  该计划的并发窗口
     */
    public static BenchPlan from(Map<String, String> options, int window) {
        long io = Options.longOf(options, "io", 10L);
        long cpu = Options.longOf(options, "cpu", 0L);
        int messages = Options.intOf(options, "messages", 20_000);
        String adapterClass = options.get("adapterClass");
        String adapterSource = options.get("adapterSource");
        Options.applyExtraClasspath(options);
        return new BenchPlan(
                window,
                Options.profileOf(options.get("profile")),
                messages,
                Options.intOf(options, "actors", 500),
                io,
                cpu,
                Options.intOf(options, "cpuPercent", 0),
                Options.intOf(options, "modulePermit", 0),
                options.get("targetModule"),
                Options.intOf(options, "mailbox", 2048),
                Options.intOf(options, "readyQueue", 65_536),
                Options.longOf(options, "timeout",
                        BenchPlan.defaultTimeoutMs(window, messages, io, cpu,
                                adapterClass != null || adapterSource != null)),
                adapterClass,
                adapterSource
        );
    }

    /**
     * {@code moduleGate} 的额度闸门该加在哪个模块上。
     * <p>
     * <b>为什么需要这个判定（2026-09-29 定案）</b>：{@code moduleGate} 靠子进程的临时 XML 写一条
     * {@code <Type name="..." cap="..."/>} 来扫类型上限，“targetModule 填哪个 actorType”决定这次扫描
     * 有没有意义。它原本**固定写驱动模块** {@link BenchPlan#DRIVER_MODULE}（{@code windowbench}）——
     * 对内置模拟负载是对的（负载确实投进这个模块），但一旦配了 {@code --adapterClass}，
     * 真实负载走的是**适配器自己声明的业务模块**，于是：
     * <ul>
     *   <li>额度加在 {@code windowbench} 上，而它这一轮几乎没有消息；</li>
     *   <li>业务模块仍是 {@code Common} 默认值（只被窗口收敛），额度**完全没被扫到**；</li>
     *   <li>工具却照旧打印"最后那个值就是该负载真正需要的模块额度" —— 把人带向错误结论。</li>
     * </ul>
     * 实测（{@code --adapterClass=...MyActorLoad} 配 {@code moduleGate}）：
     * permits = 32 / 64 / 无 三档吞吐是 792,876 / 890,976 / 812,161（差异在噪声量级），
     * 在途峰值 6 / 3 / 1 也不随额度单调变化 —— 闸门确实一点作用都没有。
     * <p>
     * <b>为什么不自动推导适配器驱动的模块</b>：适配器跑在<b>子进程</b>里，父进程要问它"你驱动哪个模块"
     * 就得先把它加载起来（{@code AdapterLoader} 甚至可能要现编译源码）。为了省一个参数而引入
     * "父进程加载业务类"这条路径，代价大于收益，失败方式也更隐蔽。所以这里选择
     * <b>要么显式给、要么直接失败</b>：猜错一个模块名会产出"看起来正常的错数字"，
     * 而失败只让人多打一个参数。
     *
     * @param options 选项表（键名同命令行，不带 {@code --}）
     * @return 闸门作用的目标模块名
     * @throws IllegalArgumentException 配了适配器却没给 {@code --targetModule} 时抛出
     */
    public static String gateModule(Map<String, String> options) {
        String explicit = options.get("targetModule");
        if (explicit != null && !explicit.isBlank()) {
            return explicit.trim();
        }
        if (!from(options, 1).usesAdapter()) {
            // 内置模拟负载：负载确实投进驱动模块，沿用原语义。
            return BenchPlan.DRIVER_MODULE;
        }
        throw new IllegalArgumentException(
                "moduleGate 配了真实适配器（" + adapterName(options) + "）时必须显式指定额度闸门加在哪个模块："
                        + "请加 --targetModule=<模块名>，填该适配器驱动/提交的那个模块（例如 sworn_user）。"
                        + " 不指定的话闸门会加在驱动模块 " + BenchPlan.DRIVER_MODULE
                        + " 上，而真实负载并不走它 —— 扫出来的曲线没有意义，"
                        + "工具却仍会打印“这就是该负载需要的额度”。"
                        + " 想一次评估多个模块，改用 advise --targets=<模块清单.xml>。");
    }

    /**
     * 这次测量用的<b>档位</b>名（写进 {@code results.tsv} / {@code history.tsv} 的 {@code profile} 列）。
     * <p>
     * 为什么留底里必须带上它：同样的窗口与 actor 数，不同档位的数字没有可比性；
     * 而 {@code --profile} 与模块自己声明的档位是两回事（见 {@code BenchResult#profileMismatchSuspected}）。
     */
    public static String profileName(Map<String, String> options) {
        return Options.profileOf(options.get("profile")).name();
    }

    /**
     * 这次测量用的<b>负载来源</b>（写进 {@code adapter} 列）：真实业务适配器类名，或"内置模拟负载"。
     * <p>
     * 光看 {@code profile} 不足以区分两种负载：内置模拟负载是基准自造的 IO/CPU
     * （数值只反映框架与调度能力），真实适配器含业务逻辑与下游。
     * 两者混在一张趋势表里而不标注，就会被当成同一类数据比较。
     */
    public static String adapterName(Map<String, String> options) {
        String adapterClass = options.get("adapterClass");
        if (adapterClass != null && !adapterClass.isBlank()) {
            String name = adapterClass.trim();
            int dot = name.lastIndexOf('.');
            return dot >= 0 ? name.substring(dot + 1) : name;
        }
        String adapterSource = options.get("adapterSource");
        if (adapterSource != null && !adapterSource.isBlank()) {
            String file = adapterSource.trim().replace('\\', '/');
            int slash = file.lastIndexOf('/');
            String base = slash >= 0 ? file.substring(slash + 1) : file;
            return base.endsWith(".java") ? base.substring(0, base.length() - ".java".length()) : base;
        }
        return "内置模拟负载";
    }
}
