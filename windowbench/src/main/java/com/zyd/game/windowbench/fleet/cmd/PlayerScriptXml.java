package com.zyd.game.windowbench.fleet.cmd;

import com.zyd.game.windowbench.SecureXml;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 玩家行为编排的 XML 加载器：把一份 {@code <player-script>} 文件变成
 * {@link CommandScenario}。
 *
 * <h2>格式</h2>
 * <pre>{@code
 * <?xml version="1.0" encoding="UTF-8"?>
 * <player-script name="sworn-read-xml" description="结义界面读型稳态（XML 版）">
 *     <setup>
 *         <sworn-create-team/>
 *         <sworn-await-usable/>
 *     </setup>
 *     <steady>
 *         <send cmd="80_0" expect="resultConst" expectValue="1"/>
 *         <send cmd="80_4" expect="resultConst" expectValue="1">
 *             <param name="start" type="int" value="0"/>
 *             <param name="end" type="int" value="20"/>
 *         </send>
 *         <sworn-burst times="10"/>
 *     </steady>
 * </player-script>
 * }</pre>
 * 规则（全部在<b>加载期</b>校验，不等到跑起来才发现）：
 * <ul>
 *   <li><b>标签名 = 原语名</b>，不认识的名字会报错并列出全部可用原语；</li>
 *   <li>{@code <steady>} 必须有且至少一条命令 —— 没有稳态段的场景登录后什么都不做，
 *       那是一次"看起来成功的空压测"；</li>
 *   <li>{@code <setup>} 可省略（纯稳态脚本，例如只用 {@code 80_0} 的轻读）；</li>
 *   <li>{@code name} 缺省时用文件名（不含扩展名）；</li>
 *   <li>每个原语的属性写错（多写/拼错）会报错并列出可用属性，
 *       而不是静默忽略那一项。</li>
 * </ul>
 *
 * <h2>为什么用 XML 而不是 JSON/YAML</h2>
 * 与本项目其它配置保持一致的心智模型，并且<b>不需要引入任何新依赖</b>
 * （{@code javax.xml} 已在用）。理由与 {@code scenario.Scenario} 那边相同，细节见那里的说明。
 *
 * <h2>并发约定</h2>
 * 本类是纯函数式工具（无状态、无静态可变字段）：{@link #load} / {@link #parse} 可以在
 * 任意线程调用，返回的对象是不可变的 {@link CommandScenario}。
 */
public final class PlayerScriptXml {

    /** 根节点标签名。 */
    public static final String ROOT_TAG = "player-script";

    private static final String SETUP_TAG = "setup";
    private static final String STEADY_TAG = "steady";
    private static final String GROUP_TAG = "group";
    private static final Set<String> ROOT_ATTRS = Set.of("name", "description");
    private static final Set<String> GROUP_ATTRS = Set.of("size");

    private PlayerScriptXml() {
    }

    /**
     * 从文件加载。
     *
     * @throws IllegalArgumentException 文件不存在、XML 非法、原语或属性写错
     * @throws IOException              读文件失败
     */
    public static CommandScenario load(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("编排文件不存在: " + file);
        }
        return parse(Files.readString(file, StandardCharsets.UTF_8), file);
    }

    /**
     * 解析编排 XML（拆出来便于单测：不需要真的落盘一个文件）。
     *
     * @param xml    编排 XML 文本
     * @param source 来源路径（只用于报错与报告；可为 null）
     */
    public static CommandScenario parse(String xml, Path source) {
        Document document = SecureXml.parse(xml.getBytes(StandardCharsets.UTF_8),
                source == null ? "(内联编排)" : source.toString());
        Element root = document.getDocumentElement();
        if (!ROOT_TAG.equals(root.getNodeName())) {
            throw new IllegalArgumentException("编排根节点必须是 <" + ROOT_TAG + ">，实际是 <"
                    + root.getNodeName() + ">" + at(source)
                    + "（若这是基准场景文件，它该由 scenario 命令加载，不是 --scenario）");
        }
        Attrs.rejectUnknown(SecureXml.attributesOf(root), "<" + ROOT_TAG + ">", ROOT_ATTRS);

        String name = SecureXml.attr(root, "name", null);
        if (name == null) {
            name = source == null ? "player-script" : fileNameWithoutExtension(source);
        }
        String summary = SecureXml.attr(root, "description", "XML 编排的玩家行为");

        CommandRegistry registry = CommandRegistry.builtin().seal();
        List<Command> setup = List.of();
        boolean setupSeen = false;
        List<Command> steady = null;
        int groupSize = 1;
        boolean groupSeen = false;
        for (Element child : SecureXml.children(root)) {
            switch (child.getNodeName()) {
                case SETUP_TAG -> {
                    requireOnce(setupSeen, SETUP_TAG, source);
                    setupSeen = true;
                    setup = parseSection(registry, child, source);
                }
                case STEADY_TAG -> {
                    requireOnce(steady != null, STEADY_TAG, source);
                    steady = parseSection(registry, child, source);
                }
                case GROUP_TAG -> {
                    requireOnce(groupSeen, GROUP_TAG, source);
                    groupSeen = true;
                    groupSize = parseGroup(child, source);
                }
                default -> throw new IllegalArgumentException("不认识的段 <" + child.getNodeName() + ">"
                        + at(source) + "；" + ROOT_TAG + " 只接受 <" + SETUP_TAG + ">、<"
                        + STEADY_TAG + "> 与 <" + GROUP_TAG + ">（命令要写在段里面）");
            }
        }
        if (steady == null) {
            throw new IllegalArgumentException("编排缺少 <" + STEADY_TAG + "> 段" + at(source)
                    + "：没有稳态段意味着玩家登录后什么都不做，那是一次空的压测");
        }
        if (steady.isEmpty()) {
            throw new IllegalArgumentException("<" + STEADY_TAG + "> 里没有任何命令" + at(source));
        }
        return new CommandScenario(name, source, summary, groupSize, setup, steady);
    }

    /**
     * 解析 {@code <group size="N"/>}：多玩家交互的分组大小。
     * <p>
     * 为什么必须在加载期校验 {@code size >= 1}：{@code size=0} 会让"组号"的计算除零，
     * 而那是运行时才炸 —— 编排写错的代价应该是几秒钟，不是一整轮压测。
     * <p>
     * {@code size=1} 与"不写 {@code <group>}"等价（每人一组、没有队友），
     * 允许写出来是为了让"我明确不分交互"这件事在 XML 里可见。
     */
    private static int parseGroup(Element element, Path source) {
        Attrs.rejectUnknown(SecureXml.attributesOf(element), "<" + GROUP_TAG + ">", GROUP_ATTRS);
        List<Element> children = SecureXml.children(element);
        if (!children.isEmpty()) {
            // 与 Attrs.rejectChildren 同一个理由：静默丢掉子元素会让人以为写了却没用上。
            throw new IllegalArgumentException("<" + GROUP_TAG + "> 不接受子元素，实际有 "
                    + children.size() + " 个" + at(source));
        }
        String raw = SecureXml.attr(element, "size", null);
        if (raw == null) {
            throw new IllegalArgumentException("<" + GROUP_TAG + "> 缺少 size 属性" + at(source));
        }
        int size;
        try {
            size = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("<" + GROUP_TAG + "> 的 size 不是整数: '" + raw + "'"
                    + at(source), e);
        }
        if (size < 1) {
            throw new IllegalArgumentException("<" + GROUP_TAG + "> 的 size 必须 >= 1，实际 " + size
                    + at(source) + "（0 会让组号计算除零）");
        }
        return size;
    }

    /**
     * 解析一个段：每个直接子元素都是一条命令，顺序就是执行顺序。
     */
    private static List<Command> parseSection(CommandRegistry registry, Element section, Path source) {
        Attrs.rejectUnknown(SecureXml.attributesOf(section), "<" + section.getNodeName() + ">", Set.of());
        List<Command> commands = new ArrayList<>();
        for (Element child : SecureXml.children(section)) {
            commands.add(registry.create(toNode(child)));
        }
        return List.copyOf(commands);
    }

    /**
     * XML 元素 → 编排节点（递归）。
     * <p>
     * 递归到叶子是必须的：{@code <repeat>} 的子命令由 {@code RepeatCommand} 自己
     * 通过注册表构造，所以整棵子树要原样传下去。
     */
    private static Node toNode(Element element) {
        List<Node> children = SecureXml.children(element).stream()
                .map(PlayerScriptXml::toNode)
                .toList();
        return new Node(element.getNodeName(), SecureXml.attributesOf(element), children);
    }

    /**
     * 保证某个段只出现一次。
     *
     * @param alreadySeen 之前是否已经见过这个段
     */
    private static void requireOnce(boolean alreadySeen, String tag, Path source) {
        if (alreadySeen) {
            throw new IllegalArgumentException("有多个 <" + tag + "> 段" + at(source)
                    + "；只允许一个（写两个时\"取哪一个\"没有正确答案，所以直接报错）");
        }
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
