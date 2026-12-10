package com.zyd.game.windowbench;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 命令行参数的解析与取值工具（{@code --key=value} 形式）。
 * <p>
 * 单独成类的原因：单次命令模式入口（{@link com.zyd.game.windowbench.cli.SingleRunMain}）与场景编排器
 * （{@code scenario.ScenarioRunner}）都要用同一套键名与默认值。
 * 两处各写一份，迟早出现"CLI 支持但编排不支持"或者默认值不一致的偏差。
 * <p>
 * 取值方法都带默认值，而不是返回 null 让调用方判空 —— 少一处判空就少一处 NPE。
 */
public final class Options {

    /**
     * 追加 classpath 的系统属性名。
     * <p>
     * 用系统属性而不是静态字段：子进程是独立 JVM，只有命令行才能把信息带过去；
     * 而父进程拼子进程 classpath（{@link BenchExecutor#childClasspath}）与
     * {@code discovery.ModuleScanner} 的扫描都读同一个属性，避免"两处各记一份、改一处漏一处"。
     */
    public static final String EXTRA_CLASSPATH_PROPERTY = "windowbench.extraClasspath";

    private Options() {
    }

    /**
     * 默认子命令：不给子命令时用它（直接跑入口类 / IDE 里点 Run 时就是这个情况）。
     */
    public static final String DEFAULT_SUBCOMMAND = "sweep";

    /**
     * 命令行拆分结果：子命令名 + 剩下的选项参数。
     *
     * @param name      子命令名（缺失时取 {@link #DEFAULT_SUBCOMMAND}）
     * @param args      属于该子命令的参数（不含子命令本身）
     * @param explicit  子命令是<b>显式</b>给出的，还是兜底默认的（用于提示"我按默认跑了什么"）
     */
    public record SubCommand(String name, String[] args, boolean explicit) {
    }

    /**
     * 把命令行拆成"子命令 + 其余参数"。
     * <p>
     * 规则：第一个<b>不以</b> {@code --} 开头的参数才是子命令；否则整条命令按默认子命令处理
     * （这样 `{@code --io=10}` 这种写法也能跑）。
     * <p>
     * 为什么单独抽出来：这段逻辑原来内联在 {@code SingleRunMain.run} 里，写法是
     * "先把命令默认成 sweep，再无条件剥掉第一个参数"，于是<b>无参数时</b>
     * {@code Arrays.copyOfRange(args, 1, 0)} 抛 {@code IllegalArgumentException("1 > 0")} ——
     * 也就是"IDE 里点 Run"这条路径从来没成功过，而报错只有一句看不懂的 "1 > 0"。
     * 抽成纯函数后可以正着测：空参数、选项在前、带子命令三种都要有对应用例。
     */
    public static SubCommand split(String[] args) {
        if (args == null || args.length == 0) {
            return new SubCommand(DEFAULT_SUBCOMMAND, new String[0], false);
        }
        if (args[0].startsWith("--")) {
            return new SubCommand(DEFAULT_SUBCOMMAND, args, false);
        }
        return new SubCommand(args[0], java.util.Arrays.copyOfRange(args, 1, args.length), true);
    }

    /**
     * 解析形如 {@code --key=value} 的参数；不带 {@code =} 的记为 {@code key=true}。
     * <p>
     * 非 {@code --} 开头的参数被忽略（子命令名在调用处已剥掉）。
     */
    public static Map<String, String> parse(String[] args) {
        Map<String, String> options = new HashMap<>();
        for (String arg : args) {
            if (!arg.startsWith("--")) {
                continue;
            }
            int eq = arg.indexOf('=');
            if (eq > 0) {
                options.put(arg.substring(2, eq), arg.substring(eq + 1));
            } else {
                options.put(arg.substring(2), "true");
            }
        }
        return options;
    }

    /**
     * 把 {@code classpath} 选项转成系统属性，供子进程拼接 classpath。
     */
    public static void applyExtraClasspath(Map<String, String> options) {
        String extra = options.get("classpath");
        if (extra != null && !extra.isBlank()) {
            System.setProperty(EXTRA_CLASSPATH_PROPERTY, extra.trim());
        }
    }

    public static int intOf(Map<String, String> options, String key, int defaultValue) {
        String value = options.get(key);
        return value == null ? defaultValue : Integer.parseInt(value.trim());
    }

    public static long longOf(Map<String, String> options, String key, long defaultValue) {
        String value = options.get(key);
        return value == null ? defaultValue : Long.parseLong(value.trim());
    }

    /**
     * 取可空的小数值：缺失返回 null（用于区分"没给"与"给了 0"）。
     */
    public static Double doubleOrNull(Map<String, String> options, String key) {
        String value = options.get(key);
        return value == null ? null : Double.valueOf(value.trim());
    }

    /**
     * 取逗号分隔的整数列表；缺失或空白返回默认值。
     */
    public static int[] intList(Map<String, String> options, String key, int[] defaultValue) {
        String value = options.get(key);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        String[] parts = value.split(",");
        int[] parsed = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            parsed[i] = Integer.parseInt(parts[i].trim());
        }
        return parsed;
    }

    /**
     * 把一组覆盖项合并进基准选项（后者覆盖前者）。
     * <p>
     * 场景编排用：场景级默认值 + 步骤级参数 = 该步骤真实生效的选项。
     */
    public static Map<String, String> merge(Map<String, String> base, Map<String, String> overrides) {
        Map<String, String> merged = new HashMap<>(base);
        merged.putAll(overrides);
        return merged;
    }

    /**
     * 便于报错时展示：把选项按 key 排序后渲染成一行。
     */
    public static String describe(Map<String, String> options) {
        List<String> keys = new ArrayList<>(options.keySet());
        keys.sort(String::compareTo);
        StringBuilder sb = new StringBuilder();
        for (String key : keys) {
            sb.append(sb.length() == 0 ? "" : " ").append(key).append('=').append(options.get(key));
        }
        return sb.toString();
    }

    /**
     * lane 名解析（大小写不敏感），非法值给出可读错误。
     * <p>
     * 旧名 {@code GLOBAL} / {@code SWORN} 映射为 {@code NORMAL} / {@code CRITICAL}：
     * 压测脚本与历史结果里仍可能出现这两个词，映射是<b>命令行兼容</b>，不是 API 兼容层。
     */
    public static com.zyd.game.actor.ActorLane profileOf(String raw) {
        String value = (raw == null ? "NORMAL" : raw).trim().toUpperCase(Locale.ROOT);
        switch (value) {
            case "GLOBAL":
                return com.zyd.game.actor.ActorLane.NORMAL;
            case "SWORN":
                return com.zyd.game.actor.ActorLane.CRITICAL;
            default:
                break;
        }
        try {
            return com.zyd.game.actor.ActorLane.valueOf(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "未知档位: " + raw + "（可用 CRITICAL / NORMAL / BEST_EFFORT）", e);
        }
    }
}
