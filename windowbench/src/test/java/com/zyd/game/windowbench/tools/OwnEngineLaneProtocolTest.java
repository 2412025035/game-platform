package com.zyd.game.windowbench.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;

/**
 * {@link OwnEngineLaneProtocol} 的测试样例自检：<b>只校验产物本身，不往进程级池里加载</b>。
 *
 * <h2>为什么刻意不调 {@code ProtobufDescriptorPool.loadFiles}</h2>
 * 那两个池是<b>进程级单例</b>，一旦在本用例里加载自建测试样例，同 JVM 的其它用例（例如
 * {@code PbCodecTest} 的"池里每个 cmd 都必须查得到类"）就会受影响 ——
 * 这是仓库里实际踩过的坑（见 {@code copilot-instructions.md} §八·一）。
 * 所以这里只解析<b>字节/文本</b>：测试样例"能不能被池子读进去"由基准的端到端运行证明
 * （它真的发出请求并收到 {@code value+1} 的响应），而那件事只有那个入口做得到。
 *
 * <h2>它守什么</h2>
 * 测试样例是"基准能不能跑"的前置条件，坏了的表现是<b>服务端 warn 一句"NOT EXIST cmd2Msg mapping"
 * 然后不回包</b>（客户端超时），而不是一条明确的错误 —— 那时人会去查"泳道是不是不通"，
 * 而真正坏掉的是描述符/映射。三条断言把这种误诊挡在前面：
 * <ul>
 *   <li>描述符集合里确实有上下行两个消息、字段名与类型对；</li>
 *   <li>映射 XML 里 {@code req}/{@code resp} 的 cmd 与类名对；</li>
 *   <li>写到目录里的就是这两份（不是写了个空目录）。</li>
 * </ul>
 */
public class OwnEngineLaneProtocolTest {

    /**
     * 描述符集合必须是可解析的 {@code FileDescriptorSet}，且两个消息的字段与扩展侧读的字段名一致。
     */
    @Test
    public void descriptorSetDescribesBothMessages() throws Exception {
        FileDescriptorSet set = FileDescriptorSet.parseFrom(OwnEngineLaneProtocol.descriptorSetBytes());

        assertEquals("夹具里应当只有一个 proto 文件", 1, set.getFileCount());
        FileDescriptorProto file = set.getFile(0);
        assertEquals("包名必须与 REQUEST_CLASS/RESPONSE_CLASS 的前缀一致",
                OwnEngineLaneProtocol.PACKAGE, file.getPackage());
        assertEquals("必须声明 proto3（proto2 的默认值语义不同，会让回显断言变味）",
                "proto3", file.getSyntax());

        DescriptorProto request = messageNamed(file, "BenchLaneRequest");
        assertEquals("上行必须同时有 value 与 filler 两个字段",
                2, request.getFieldCount());
        assertField(request, OwnEngineLaneProtocol.FIELD_VALUE,
                FieldDescriptorProto.Type.TYPE_INT32);
        assertField(request, OwnEngineLaneProtocol.FIELD_FILLER,
                FieldDescriptorProto.Type.TYPE_STRING);

        DescriptorProto response = messageNamed(file, "BenchLaneResponse");
        assertEquals("下行只需要 value 一个字段", 1, response.getFieldCount());
        assertField(response, OwnEngineLaneProtocol.FIELD_VALUE,
                FieldDescriptorProto.Type.TYPE_INT32);
    }

    /**
     * 映射 XML 必须把 {@link OwnEngineLaneProtocol#CMD} 同时指到上下行两个类。
     * <p>
     * 只指一边是很容易犯的错（`req` 写了、`resp` 漏了）：症状是"请求进得来、响应发不出去"，
     * 而压测端看到的是超时。
     */
    @Test
    public void mappingXmlMapsTheCmdToBothDirections() throws Exception {
        Document document = parseXml(OwnEngineLaneProtocol.mappingXml());
        NodeList files = document.getElementsByTagName("File");
        assertEquals("映射里应当只有一个 proto 文件", 1, files.getLength());
        Element file = (Element) files.item(0);
        assertEquals("包名必须与描述符集合一致（不一致时池子查不到类名）",
                OwnEngineLaneProtocol.PACKAGE, file.getAttribute("package"));

        Element req = firstChild(file, "req");
        Element resp = firstChild(file, "resp");
        assertEquals("上行 cmd 不对", OwnEngineLaneProtocol.CMD, req.getAttribute("cmd"));
        assertEquals("下行 cmd 不对", OwnEngineLaneProtocol.CMD, resp.getAttribute("cmd"));
        assertEquals("上行类名不对（映射里写的是简单名，池子按 package 拼全名）",
                "BenchLaneRequest", req.getAttribute("message"));
        assertEquals("下行类名不对", "BenchLaneResponse", resp.getAttribute("message"));
    }

    /**
     * 常量之间的自洽：类名必须是"包名 + 简单名"，否则映射与描述符各指一半，
     * 表现是池子查得到 cmd 却建不出消息。
     */
    @Test
    public void classNamesArePackagePlusSimpleName() {
        assertEquals(OwnEngineLaneProtocol.PACKAGE + ".BenchLaneRequest",
                OwnEngineLaneProtocol.REQUEST_CLASS);
        assertEquals(OwnEngineLaneProtocol.PACKAGE + ".BenchLaneResponse",
                OwnEngineLaneProtocol.RESPONSE_CLASS);
        assertTrue("cmd 不能是真实产物里的 0_0/0_1（使用会覆盖真实映射，见类注释）",
                !OwnEngineLaneProtocol.CMD.equals("0_0") && !OwnEngineLaneProtocol.CMD.equals("0_1"));
    }

    /**
     * {@code writeFixture} 必须真的落下两份文件，而且落下的内容与内存里的一致
     * （"写了个空目录"是最难查的一种坏法：路径存在、加载静默返回）。
     */
    @Test
    public void writeFixtureWritesBothFiles() throws Exception {
        Path dir = Files.createTempDirectory("lane-fixture");
        try {
            Path descriptorSet = OwnEngineLaneProtocol.writeFixture(dir);

            assertTrue("描述符集合文件不存在：" + descriptorSet, Files.isRegularFile(descriptorSet));
            assertEquals("描述符集合文件内容与内存里的不一致",
                    OwnEngineLaneProtocol.descriptorSetBytes().length, Files.size(descriptorSet));
            FileDescriptorSet.parseFrom(Files.readAllBytes(descriptorSet));

            Path mapping = dir.resolve(OwnEngineLaneProtocol.MAPPING_FILE);
            assertTrue("映射文件不存在：" + mapping, Files.isRegularFile(mapping));
            parseXml(Files.readString(mapping, StandardCharsets.UTF_8));
        } finally {
            Files.deleteIfExists(dir.resolve(OwnEngineLaneProtocol.DESCRIPTOR_SET_FILE));
            Files.deleteIfExists(dir.resolve(OwnEngineLaneProtocol.MAPPING_FILE));
            Files.deleteIfExists(dir);
        }
    }

    private static DescriptorProto messageNamed(FileDescriptorProto file, String simpleName) {
        for (DescriptorProto message : file.getMessageTypeList()) {
            if (message.getName().equals(simpleName)) {
                return message;
            }
        }
        throw new AssertionError("描述符集合里没有消息 " + simpleName);
    }

    private static void assertField(DescriptorProto message, String name,
                                    FieldDescriptorProto.Type expectedType) {
        for (FieldDescriptorProto field : message.getFieldList()) {
            if (field.getName().equals(name)) {
                assertEquals("字段 " + name + " 的类型不对", expectedType, field.getType());
                return;
            }
        }
        throw new AssertionError(message.getName() + " 里没有字段 " + name);
    }

    private static Element firstChild(Element parent, String tagName) {
        NodeList nodes = parent.getElementsByTagName(tagName);
        assertTrue(parent.getTagName() + " 里没有 <" + tagName + ">", nodes.getLength() > 0);
        return (Element) nodes.item(0);
    }

    /** 与 actor 的配置解析同款安全设置：禁 DTD 与外部实体（基准测试样例也不该开这个口子）。 */
    private static Document parseXml(String xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        DocumentBuilder builder = factory.newDocumentBuilder();
        return builder.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }
}
