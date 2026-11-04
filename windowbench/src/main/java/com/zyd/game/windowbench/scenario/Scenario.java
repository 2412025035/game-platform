package com.zyd.game.windowbench.scenario;

import com.zyd.game.windowbench.SecureXml;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 压测场景：一份可编排的脚本，按顺序描述多步压测。格式为 <b>XML</b>。
 * <p>
 * 与框架配置（{@code actor/actor_runtime.xml}）保持同一种格式，理由：
 * <ul>
 *   <li>本项目已有 XML 解析能力（{@code javax.xml}），<b>不需要引入任何新依赖</b>；
 *       换 JSON/YAML 要么加库、要么自己写一个容错规则复杂的解析器；</li>
 *   <li>XML 有<b>标准的转义与结构校验</b>：少标签、拼错属性会立刻报出位置，
 *       而自定义行式格式只能靠自己写的错误处理，容易静默曲解；</li>
 *   <li>IDE 对 XML 有结构高亮、折叠、跳转，长场景读起来清楚得多；</li>
 *   <li>改配置的人不需要再学一套 mini 语法 —— 与框架配置同一套心智模型。</li>
 * </ul>
 *
 * <h2>格式</h2>
 * <pre>{@code
 * <?xml version="1.0" encoding="UTF-8"?>
 * <Scenario name="Sworn 模块容量评估" onFail="continue">
 *
 *     <!-- 全局默认：所有 <run> 继承；属性名就是命令行选项名，新增选项不用改解析器 -->
 *     <defaults profile="SWORN" actors="2000"
 *               adapterClass="com.zyd.game.windowbench.loads.MyActorLoad"/>
 *
 *     <phase name="1. 预热">
 *         <echo>先烧掉 JIT 与 actor 创建的一次性开销</echo>
 *         <run command="single" window="512" messages="100000"/>
 *         <expect metric="rejected" equals="0"/>
 *         <pause seconds="5"/>
 *     </phase>
 *
 *     <phase name="2. 窗口阶梯">
 *         <run command="sweep" windows="64,128,256,512" messages="200000"/>
 *         <expect metric="rejected" equals="0"/>
 *         <expect metric="e2eP99ms" max="500"/>
 *     </phase>
 *
 *     <!-- 步骤也可以直接放在 Scenario 下（不带 phase，只影响报告分组） -->
 *     <run command="single" window="256" messages="50000"/>
 * </Scenario>
 * }</pre>
 *
 * <h2>断言写法：用 {@code max} / {@code min} / {@code equals}，不写运算符</h2>
 * XML 属性里的 {@code <} 必须转义成 {@code &lt;}，写成
 * {@code <expect metric="e2eP99ms" op="&lt;" value="500"/>} 又长又容易看漏。
 * 因此直接提供三种语义明确的属性：{@code max}（不得超过）、{@code min}（至少要达到）、
 * {@code equals}（必须相等，典型是背压计数必须为 0）。
 * 三者只能选一个 —— 同时写两个会在加载期报错，而不是取其一静默生效。
 *
 * <h2>为什么断言按"每一行"求值</h2>
 * {@code sweep} 会产生多行（每个窗口一行）。若只检查"最后一行"或"最大值"，
 * 就漏掉了"中间某个窗口已经劣化"这种最需要发现的情况。
 *
 * @param name     场景名（取根节点 {@code name} 属性；缺省时用文件名）
 * @param source   场景文件路径（null 表示由代码内联构造）
 * @param defaults 全局默认选项（{@code <defaults>} 的属性）
 * @param steps    按顺序执行的步骤
 */
public record Scenario(String name, Path source, Map<String, String> defaults, List<Step> steps) {

    /**
     * 根节点标签名。
     */
    public static final String ROOT_TAG = "Scenario";

    /**
     * 一步操作。密封接口让"有哪些步骤"在编译期就是封闭集合 ——
     * 新增一种步骤时，所有 {@code switch} 会强制跟上，不会漏处理。
     */
    public sealed interface Step permits Phase, Run, Pause, Expect, Echo {
    }

    /**
     * 阶段标记：只影响报告分组。
     */
    public record Phase(String name) implements Step {
    }

    /**
     * 执行一次基准。
     *
     * @param command 命令名（sweep / single / modulegate / calibrate，已归一成小写）
     * @param options 该步的选项（尚未与全局默认合并）
     */
    public record Run(String command, Map<String, String> options) implements Step {
    }

    /**
     * 停顿若干秒。
     */
    public record Pause(long seconds) implements Step {
    }

    /**
     * 断言：对最近一次 {@code run} 的每一行结果求值。
     *
     * @param metric   指标名
     * @param operator 由 {@code max}/{@code min}/{@code equals} 归一出来的运算符（{@code <= >= =}）
     * @param value    期望值
     * @param raw      便于报告展示的文本（例如 {@code e2eP99ms<=500}）
     */
    public record Expect(String metric, String operator, double value, String raw) implements Step {

        /**
         * 对一行结果求值。
         *
         * @return true 表示满足
         */
        public boolean test(double actual) {
            return switch (operator) {
                case "<=" -> actual <= value;
                case ">=" -> actual >= value;
                case "=" -> Math.abs(actual - value) < 1e-9;
                default -> throw new IllegalStateException("未知运算符: " + operator);
            };
        }

        /**
         * 便于报告展示的文本。
         */
        public String describe() {
            return raw;
        }
    }

    /**
     * 打印一行。
     */
    public record Echo(String text) implements Step {
    }

    /**
     * 读取并解析场景文件。
     */
    public static Scenario load(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("场景文件不存在: " + file);
        }
        return parse(Files.readString(file, StandardCharsets.UTF_8), file);
    }

    /**
     * 解析场景 XML（拆出来便于单测：不需要真的落盘一个文件）。
     *
     * @param xml    场景 XML 文本
     * @param source 来源路径（仅用于报告与错误信息；可为 null）
     */
    static Scenario parse(String xml, Path source) {
        // 安全策略（XXE 防护）与 DOM 遍历统一走 SecureXml：两套 XML 编排共用一份实现，
        // 免得"新增一个入口时漏掉一条禁用外部实体的设置"（那种漏在测试里看不出来）。
        Document document = SecureXml.parse(xml.getBytes(StandardCharsets.UTF_8),
                source == null ? "(内联场景)" : source.toString());
        Element root = document.getDocumentElement();
        if (!ROOT_TAG.equals(root.getNodeName())) {
            throw new IllegalArgumentException(
                    "场景根节点必须是 <" + ROOT_TAG + ">，实际是 <" + root.getNodeName() + ">" + at(source));
        }

        Map<String, String> defaults = new LinkedHashMap<>();
        List<Step> steps = new ArrayList<>();
        for (Element child : SecureXml.children(root)) {
            if ("defaults".equals(child.getNodeName())) {
                defaults.putAll(SecureXml.attributesOf(child));
            } else if ("phase".equals(child.getNodeName())) {
                String phaseName = requireAttr(child, "name", "<phase>", source);
                steps.add(new Phase(phaseName));
                // 阶段内的步骤展开进同一序列：执行时"顺序"是唯一语义，
                // 嵌套只是给人读的。模型里不保留层级，避免两套遍历逻辑。
                for (Element inner : SecureXml.children(child)) {
                    steps.add(parseStep(inner, source));
                }
            } else {
                steps.add(parseStep(child, source));
            }
        }

        if (steps.isEmpty()) {
            throw new IllegalArgumentException("场景里没有任何步骤（至少需要一个 <run>）" + at(source));
        }
        String name = SecureXml.attr(root, "name", null);
        if (name == null) {
            name = source == null ? "scenario" : fileNameWithoutExtension(source);
        }
        return new Scenario(name, source, Map.copyOf(defaults), List.copyOf(steps));
    }

    /**
     * 解析单个步骤节点。
     */
    private static Step parseStep(Element element, Path source) {
        return switch (element.getNodeName()) {
            case "echo" -> new Echo(SecureXml.textOf(element));
            case "pause" -> new Pause(parseSeconds(element, source));
            case "run" -> parseRun(element, source);
            case "expect" -> parseExpect(element, source);
            default -> throw new IllegalArgumentException(
                    "不认识的节点 <" + element.getNodeName() + ">" + at(source)
                            + "（可用 defaults / phase / echo / pause / run / expect）");
        };
    }

    /**
     * 解析 {@code <run command="..." 选项="..."/>}。
     * <p>
     * 属性名直接当命令行选项名用（{@code window} / {@code messages} / {@code adapterClass} …），
     * 于是<b>新增一个基准选项不需要改解析器</b>；只有 {@code command} 是结构属性，不进选项表。
     */
    private static Run parseRun(Element element, Path source) {
        String command = requireAttr(element, "command", "<run>", source);
        Map<String, String> options = new LinkedHashMap<>(SecureXml.attributesOf(element));
        options.remove("command");
        // 命令名归一成小写：XML 里写 moduleGate 与 modulegate 都能用，分派处只比对一种形式
        // （历史上这里出过"存小写、比驼峰"导致命令被判为不支持的 bug）。
        return new Run(command.toLowerCase(Locale.ROOT), options);
    }

    /**
     * 解析 {@code <expect metric="..." max|min|equals="..."/>}。
     */
    private static Expect parseExpect(Element element, Path source) {
        String metric = requireAttr(element, "metric", "<expect>", source);
        List<String> provided = new ArrayList<>();
        for (String key : new String[]{"max", "min", "equals"}) {
            if (SecureXml.attr(element, key, null) != null) {
                provided.add(key);
            }
        }
        if (provided.size() != 1) {
            throw new IllegalArgumentException(
                    "<expect> 必须且只能给 max / min / equals 之一（实际给了 " + provided.size() + " 个）"
                            + at(source) + "，metric=" + metric);
        }
        String key = provided.get(0);
        double value = parseNumber(SecureXml.attr(element, key, null), key, source);
        String operator = switch (key) {
            case "max" -> "<=";
            case "min" -> ">=";
            default -> "=";
        };
        return new Expect(metric, operator, value, metric + operator + trimNumber(value));
    }

    private static long parseSeconds(Element element, Path source) {
        double seconds = parseNumber(SecureXml.attr(element, "seconds", null), "seconds", source);
        if (seconds < 0) {
            throw new IllegalArgumentException("<pause> 的 seconds 不能为负" + at(source));
        }
        return (long) seconds;
    }

    private static double parseNumber(String raw, String what, Path source) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("缺少数值属性: " + what + at(source));
        }
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("值不是数字: " + what + "=" + raw + at(source), e);
        }
    }

    private static String requireAttr(Element element, String name, String owner, Path source) {
        String value = SecureXml.attr(element, name, null);
        if (value == null) {
            throw new IllegalArgumentException(owner + " 缺少 " + name + " 属性" + at(source));
        }
        return value;
    }

    /**
     * 数字渲染：整数不带小数点（{@code 0} 而不是 {@code 0.0}），报告里读起来更像人话。
     */
    private static String trimNumber(double value) {
        return value == Math.rint(value) ? String.valueOf((long) value) : String.valueOf(value);
    }

    private static String at(Path source) {
        return source == null ? "" : "（" + source + "）";
    }

    private static String fileNameWithoutExtension(Path file) {
        String fileName = file.getFileName().toString();
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }
}
