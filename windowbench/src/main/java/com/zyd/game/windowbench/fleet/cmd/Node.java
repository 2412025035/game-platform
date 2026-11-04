package com.zyd.game.windowbench.fleet.cmd;

import java.util.List;
import java.util.Map;

/**
 * 编排树里的一个节点：<b>标签名 + 属性 + 子节点</b>（对外 API 的输入形态）。
 *
 * <h2>为什么要有这一层，而不是让命令直接读 XML</h2>
 * 分开之后职责各只有一件：
 * <ul>
 *   <li>{@link PlayerScriptXml} 负责"XML 文本 → 这棵树"，只管格式与报错位置；</li>
 *   <li>{@link CommandRegistry} 负责"这棵树 → 命令对象"，只管名字分派；</li>
 *   <li>每个 {@link Command} 只读自己那一层的属性与子节点。</li>
 * </ul>
 * 合在一起的后果是"每个命令都要会读 XML"：加一个原语就得重复一遍解析与转义处理，
 * 而且用例想构造一棵编排树时必须先拼一段 XML 字符串。
 *
 * <h2>并发约定</h2>
 * 不可变记录；{@code attributes} 与 {@code children} 在构造时复制成不可变集合，
 * 所以命令实例可以安全地被多个玩家线程共用（见 {@link Command} 的并发约定）。
 *
 * @param name       标签名（= 原语名，例如 {@code send}）
 * @param attributes 属性（值已 trim；顺序保留，便于报错时按原样打印）
 * @param children   子节点（顺序保留；顺序就是执行顺序）
 */
public record Node(String name, Map<String, String> attributes, List<Node> children) {

    public Node {
        attributes = Map.copyOf(attributes);
        children = List.copyOf(children);
    }

    /** 没有属性也没有子节点的节点（用例构造用）。 */
    public static Node of(String name) {
        return new Node(name, Map.of(), List.of());
    }

    /** 只有属性的节点（用例构造用）。 */
    public static Node of(String name, Map<String, String> attributes) {
        return new Node(name, attributes, List.of());
    }

    /** 带子节点的节点（用例构造用）。 */
    public static Node of(String name, Map<String, String> attributes, List<Node> children) {
        return new Node(name, attributes, children);
    }

    /** 取属性值；不存在返回 null。 */
    public String attr(String key) {
        return attributes.get(key);
    }
}
