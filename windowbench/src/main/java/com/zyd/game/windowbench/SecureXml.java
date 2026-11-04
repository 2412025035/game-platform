package com.zyd.game.windowbench;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 读 XML 的公共入口：<b>安全策略与 DOM 遍历只有这一份</b>。
 *
 * <h2>为什么必须收在一处</h2>
 * 本工程有两套 XML 编排（{@code scenario} 包的基准场景、{@code fleet.cmd} 包的玩家行为编排），
 * 它们都要"解析 → 遍历子元素 → 读属性"。各写一份的后果不是"多几行代码"，
 * 而是<b>安全策略会漂移</b>：新增的入口照抄时漏掉一条禁用外部实体的设置，
 * 而那个漏掉的地方在测试里完全看不出来（只有真的喂进恶意 XML 才会暴露）。
 * DOM 遍历同理 —— 两处对"空属性算不算给了值"的判断一旦不同，
 * 同一个 XML 在两个入口下的行为就不一样。
 *
 * <h2>XXE 防护（按不可信输入处理）</h2>
 * 这些文件虽然是"自己人写的"，但仍按不可信输入处理：禁用 DOCTYPE 就从根上
 * 断掉"读本地文件 / 发外部请求"这一类问题，且不依赖具体解析器实现。
 * {@code ACCESS_EXTERNAL_*} 是第二道防线（个别老解析器不认识，故单独兜住）。
 */
public final class SecureXml {

    private SecureXml() {
    }

    /**
     * 解析一段 UTF-8 的 XML 文本。
     *
     * @param utf8 XML 文本（按 UTF-8 编码）
     * @param what 出错信息里用来定位的描述（例如文件路径）
     * @throws IllegalArgumentException 解析失败或根节点不合法
     */
    public static Document parse(byte[] utf8, String what) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            try {
                factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
                factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            } catch (IllegalArgumentException ignored) {
                // 老解析器不认识这两个属性；上面已禁用 DOCTYPE，防护依然成立。
            }
            return factory.newDocumentBuilder().parse(new ByteArrayInputStream(utf8));
        } catch (Exception e) {
            throw new IllegalArgumentException("XML 解析失败（" + what + "）: " + e.getMessage(), e);
        }
    }

    /**
     * 直接子元素（跳过文本、注释、空白节点）。
     * <p>
     * 必须过滤节点类型：{@code getChildNodes()} 会把元素之间的缩进与换行也当成节点，
     * 不过滤的话"有几个子元素"会随格式变化 —— 于是"加一行缩进就报参数错"。
     */
    public static List<Element> children(Element parent) {
        List<Element> elements = new ArrayList<>();
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            if (node.getNodeType() == Node.ELEMENT_NODE) {
                elements.add((Element) node);
            }
        }
        return elements;
    }

    /** 元素的全部属性（值已 trim）。 */
    public static Map<String, String> attributesOf(Element element) {
        Map<String, String> map = new LinkedHashMap<>();
        NamedNodeMap attributes = element.getAttributes();
        for (int i = 0; i < attributes.getLength(); i++) {
            Node attribute = attributes.item(i);
            map.put(attribute.getNodeName(), attribute.getNodeValue().trim());
        }
        return map;
    }

    /** 取属性；不存在或只有空白时返回 {@code defaultValue}。 */
    public static String attr(Element element, String name, String defaultValue) {
        String value = element.getAttribute(name);
        if (value == null) {
            return defaultValue;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? defaultValue : trimmed;
    }

    /** 元素文本（trim 掉首尾空白）。 */
    public static String textOf(Element element) {
        String text = element.getTextContent();
        return text == null ? "" : text.trim();
    }
}
