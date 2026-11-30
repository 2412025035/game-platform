package com.zyd.game.config.schema;

import com.zyd.game.config.schema.FieldSpec;
import com.zyd.game.config.schema.TypeText;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * <b>把表描述符（XML）读成 {@link TableDescriptor}</b>。
 *
 * <h2>格式</h2>
 * <pre>{@code
 * <Table name="prop" workbook="item.prop.xlsx">
 *   <Sheet name="道具" labelRow="1" dataStartRow="3">
 *     <Field name="id"    column="编号"     type="int"     key="true"/>
 *     <Field name="limit" column="物品上限" type="int:>=0" default="0"/>
 *   </Sheet>
 * </Table>
 * }</pre>
 *
 * <h2>为什么是 XML 而不是 YAML / JSON</h2>
 * 它要同时满足三件事：<b>一处能看全</b>（读哪个文件、哪个 Sheet、从第几行、有哪些字段、
 * 什么类型）、<b>能评审</b>（文本 diff）、<b>能写注释</b>（为什么这一列是可空的）。
 * 旧导表工具用的就是 XML，团队已经熟悉；换格式的收益不足以抵消重新学习的成本。
 *
 * <h2>为什么严格拒绝未知属性与未知元素</h2>
 * 拼错的属性（{@code dataStartRow} 写成 {@code dataStartline}）如果被静默忽略，
 * 后果是「配了没生效」：工具按默认值跑，产物看起来完全正常。所以这里一律报错并列出允许的属性。
 *
 * <h2>XXE</h2>
 * 关闭 DOCTYPE（{@code disallow-doctype-decl}）：描述符是内部文件，不需要外部实体；
 * 开着它等于允许「配置文件读本机任意文件」。
 *
 * <p><b>并发</b>：无状态，静态方法可并发调用（每次调用新建 DocumentBuilder）。
 */
public final class DescriptorParser {

    private static final Set<String> TABLE_ATTRS = Set.of("name", "workbook");
    private static final Set<String> SHEET_ATTRS = Set.of("name", "table", "labelRow", "dataStartRow");
    private static final Set<String> FIELD_ATTRS =
            Set.of("name", "column", "type", "key", "optional", "default");

    private DescriptorParser() {
    }

    /** 从文件读。 */
    public static TableDescriptor parse(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return parse(in, file.toString());
        }
    }

    /**
     * 从流读。
     *
     * @param in         内容
     * @param sourceName 来源（只用于报错）
     * @throws IllegalArgumentException 结构或属性不合法（消息里带行号与元素名）
     */
    public static TableDescriptor parse(InputStream in, String sourceName) throws IOException {
        Document document;
        try {
            document = newBuilder().parse(in);
        } catch (SAXParseException e) {
            throw new IllegalArgumentException("描述符 XML 语法错误（" + sourceName + " 第 "
                    + e.getLineNumber() + " 行第 " + e.getColumnNumber() + " 列）：" + e.getMessage(), e);
        } catch (SAXException e) {
            throw new IllegalArgumentException("描述符 XML 无法解析（" + sourceName + "）：" + e.getMessage(), e);
        }

        Element root = document.getDocumentElement();
        requireTag(root, "Table", sourceName);
        rejectUnknownAttributes(root, TABLE_ATTRS, sourceName);

        String table = requiredAttribute(root, "name", sourceName);
        String workbook = optionalAttribute(root, "workbook");

        List<SheetDescriptor> sheets = new ArrayList<>();
        for (Element sheet : children(root, "Sheet", sourceName)) {
            sheets.add(parseSheet(sheet, sourceName));
        }
        if (sheets.isEmpty()) {
            throw new IllegalArgumentException("描述符里没有任何 <Sheet>（" + sourceName + "）");
        }
        return new TableDescriptor(table, workbook, sheets);
    }

    private static SheetDescriptor parseSheet(Element element, String sourceName) {
        rejectUnknownAttributes(element, SHEET_ATTRS, sourceName);
        String name = requiredAttribute(element, "name", sourceName);
        String table = requiredAttribute(element, "table", sourceName);
        int labelRow = intAttribute(element, "labelRow", 1, sourceName);
        String dataStartRowText = optionalAttribute(element, "dataStartRow");
        if (dataStartRowText == null) {
            throw new IllegalArgumentException("Sheet「" + name + "」缺少 dataStartRow："
                    + "必须显式写「第几行开始是数据」—— 不同 Sheet 的表头行数不同，猜错会吃掉一行数据");
        }
        int dataStartRow = parsePositiveInt(dataStartRowText, "dataStartRow", name, sourceName);

        List<FieldSpec> fields = new ArrayList<>();
        Set<String> names = new LinkedHashSet<>();
        Set<String> columns = new LinkedHashSet<>();
        for (Element field : children(element, "Field", sourceName)) {
            rejectUnknownAttributes(field, FIELD_ATTRS, sourceName);
            FieldSpec spec = parseField(field, sourceName);
            if (!names.add(spec.name())) {
                throw new IllegalArgumentException("Sheet「" + name + "」里字段名「" + spec.name()
                        + "」重复（" + sourceName + "）");
            }
            if (!columns.add(spec.column())) {
                throw new IllegalArgumentException("Sheet「" + name + "」里列「" + spec.column()
                        + "」被两个字段同时引用（" + sourceName + "）");
            }
            fields.add(spec);
        }
        return new SheetDescriptor(name, table, labelRow, dataStartRow, fields);
    }

    private static FieldSpec parseField(Element element, String sourceName) {
        String name = requiredAttribute(element, "name", sourceName);
        String column = requiredAttribute(element, "column", sourceName);
        String type = requiredAttribute(element, "type", sourceName);
        boolean key = booleanAttribute(element, "key", sourceName);
        boolean optional = booleanAttribute(element, "optional", sourceName);
        String defaultValue = optionalAttribute(element, "default");

        FieldSpec base;
        try {
            base = TypeText.parse(type, name, column, key);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("字段「" + name + "」（列「" + column + "」）："
                    + e.getMessage() + "（" + sourceName + "）", e);
        }

        // 有默认值 = 可以空：否则「必填」与「default=」会互相矛盾，而校验只会报「必填为空」。
        boolean required = (optional || defaultValue != null) ? false : base.required();
        return new FieldSpec(base.name(), base.column(), base.kind(), base.key(), required,
                base.min(), base.max(), base.maxLength(), base.enumValues(),
                base.refTarget(), base.refRequireAll(), defaultValue);
    }

    private static DocumentBuilder newBuilder() {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setExpandEntityReferences(false);
            factory.setNamespaceAware(false);
            return factory.newDocumentBuilder();
        } catch (ParserConfigurationException e) {
            throw new IllegalStateException("无法创建 XML 解析器", e);
        }
    }

    private static void requireTag(Element element, String tag, String sourceName) {
        if (!tag.equals(element.getTagName())) {
            throw new IllegalArgumentException("描述符的根元素必须是 <" + tag + ">，实际是 <"
                    + element.getTagName() + ">（" + sourceName + "）");
        }
    }

    private static List<Element> children(Element parent, String tag, String sourceName) {
        List<Element> result = new ArrayList<>();
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE) {
                continue;
            }
            Element element = (Element) node;
            if (tag.equals(element.getTagName())) {
                result.add(element);
            } else {
                throw new IllegalArgumentException("元素 <" + parent.getTagName() + "> 里出现未知元素 <"
                        + element.getTagName() + ">；只允许 <" + tag + ">（" + sourceName + "）");
            }
        }
        return result;
    }

    private static void rejectUnknownAttributes(Element element, Set<String> allowed, String sourceName) {
        for (int i = 0; i < element.getAttributes().getLength(); i++) {
            String name = element.getAttributes().item(i).getNodeName();
            if (!allowed.contains(name)) {
                throw new IllegalArgumentException("元素 <" + element.getTagName() + "> 上的属性「" + name
                        + "」不认识；允许的属性：" + allowed + "（" + sourceName + "）");
            }
        }
    }

    private static String requiredAttribute(Element element, String name, String sourceName) {
        String value = optionalAttribute(element, name);
        if (value == null) {
            throw new IllegalArgumentException("元素 <" + element.getTagName() + "> 缺少属性「" + name
                    + "」（" + sourceName + "）");
        }
        return value;
    }

    private static String optionalAttribute(Element element, String name) {
        if (!element.hasAttribute(name)) {
            return null;
        }
        String value = element.getAttribute(name).trim();
        return value.isEmpty() ? null : value;
    }

    private static int intAttribute(Element element, String name, int defaultValue, String sourceName) {
        String value = optionalAttribute(element, name);
        return value == null ? defaultValue : parsePositiveInt(value, name, element.getTagName(), sourceName);
    }

    private static int parsePositiveInt(String text, String what, String owner, String sourceName) {
        int value;
        try {
            value = Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(owner + " 的 " + what + " 不是整数：「" + text + "」（"
                    + sourceName + "）");
        }
        if (value < 1) {
            throw new IllegalArgumentException(owner + " 的 " + what + " 必须 >= 1（实际 " + value + "，"
                    + sourceName + "）");
        }
        return value;
    }

    private static boolean booleanAttribute(Element element, String name, String sourceName) {
        String value = optionalAttribute(element, name);
        if (value == null) {
            return false;
        }
        if ("true".equalsIgnoreCase(value)) {
            return true;
        }
        if ("false".equalsIgnoreCase(value)) {
            return false;
        }
        throw new IllegalArgumentException("元素 <" + element.getTagName() + "> 的 " + name
                + " 只能是 true / false（实际「" + value + "」，" + sourceName + "）");
    }
}
