package com.zyd.game.engine.message.cmd;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.zyd.game.protobuf.support.ProtobufDescriptorPool;
import com.zyd.game.protobuf.support.ProtobufMappingPool;
import com.zyd.game.protobuf.support.ProtobufMappingPool.ProtobufMappingType;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 引擎用例用的<b>自包含</b> protobuf 协议测试样例：一份最小 {@code FileDescriptorSet}
 * （{@code .ds}）+ 一份同构的 cmd 映射 XML —— 也就是"proto 资源路径"这两个系统属性指向的
 * 那种目录。整个引擎测试树里<b>只有这一处定义</b>（2026-10-14 从 {@code CmdPbWireFormatTest}
 * 里抽出来，让"字节级线格式用例"与"端到端用例"用同一份协议）。
 *
 * <h2>为什么自建而不是用仓库里的真实产物</h2>
 * 真实的 {@code .ds} / {@code proto_mapping.xml} 是外部的 {@code 业务服工程} 的构建产物
 * （见 {@code proto/} 与 {@code server/} 下的 generate-sources）：既不在 classpath 上，
 * 也不该让自有模块的用例去依赖一个"最终会被删掉的模块"的输出。
 * 自建测试样例覆盖的是<b>同一套解析路径</b>（{@code ProtobufDescriptorPool} +
 * {@code ProtobufMappingPool}），但用例离线可跑、结果确定。
 *
 * <h2>协议内容（只有两个消息）</h2>
 * {@code test.xtwire.TestRequest{int32 value}} 上行、
 * {@code test.xtwire.TestResponse{int32 value, string text}} 下行，cmd 固定 {@link #CMD}。
 *
 * <h2>进程级池的两个坑（改这里的用法前必读）</h2>
 * <ul>
 * <li>{@code ProtobufDescriptorPool} / {@code ProtobufMappingPool} 都是<b>进程级单例</b>，
 * 且行为<b>不对称</b>：描述符池会被后一次 {@code loadFiles} <b>替换</b>，映射池则<b>保留</b>旧条目
 * （实测于 windowbench，见其 copilot-instructions §八·一）。所以"再塞一份自建测试样例"会让
 * 先加载的那份描述符消失、映射却还在。</li>
 * <li>因此本类<b>不</b>提供"各用例各造一份协议"的用法：要么用这里这一份（全测试树共用），
 * 要么确认没有别的用例对整池做全量断言。引擎测试树里只有 {@link CmdPbWireFormatTest}
 * 与本测试样例的使用者碰这两个池，且都只断言自己的条目 —— 这是"共用一份"能成立的前提。</li>
 * </ul>
 *
 * <h2>并发约定</h2>
 * 纯静态工具，无状态；写文件与装池只在用例启动期（{@code @BeforeClass} / 用例体内）调用，
 * 不保证并发安全（两个池自己也只支持启动期加载）。
 */
public final class CmdWireFixture {

    /** protobuf 包名。 */
    public static final String PACKAGE = "test.xtwire";

    /** 上行消息类名（{@code ProtobufMessage.create} 与映射池用的都是这个全名）。 */
    public static final String REQUEST_CLASS = PACKAGE + ".TestRequest";

    /** 下行消息类名。 */
    public static final String RESPONSE_CLASS = PACKAGE + ".TestResponse";

    /** 本测试样例唯一的 cmd。 */
    public static final String CMD = "T_1";

    /** 上下行共用的字段名。 */
    public static final String FIELD_VALUE = "value";

    /** 下行消息独有的字段名（用来证明响应确实按映射池里的描述符序列化）。 */
    public static final String FIELD_TEXT = "text";

    /** {@code .proto} 文件名（写进描述符集，映射 XML 的 {@code <File file=...>} 要与它一致）。 */
    public static final String PROTO_FILE_NAME = "xt_wire_fixture.proto";

    /** 描述符集文件名（{@code ProtobufDescriptorPool.loadFiles} 递归读目录里的 {@code .ds}）。 */
    public static final String DESCRIPTOR_SET_FILE = "fixture.ds";

    /** 映射文件名。 */
    public static final String MAPPING_FILE = "fixture_mapping.xml";

    private CmdWireFixture() {
    }

    /** 描述符集合的字节（{@code .ds} 文件内容）。 */
    public static byte[] descriptorSetBytes() {
        DescriptorProto request = DescriptorProto.newBuilder()
                .setName("TestRequest")
                .addField(int32Field(FIELD_VALUE, 1))
                .build();
        DescriptorProto response = DescriptorProto.newBuilder()
                .setName("TestResponse")
                .addField(int32Field(FIELD_VALUE, 1))
                .addField(stringField(FIELD_TEXT, 2))
                .build();
        FileDescriptorProto file = FileDescriptorProto.newBuilder()
                .setName(PROTO_FILE_NAME)
                .setPackage(PACKAGE)
                .setSyntax("proto3")
                .addMessageType(request)
                .addMessageType(response)
                .build();
        return FileDescriptorSet.newBuilder().addFile(file).build().toByteArray();
    }

    /**
     * cmd 映射的 XML 内容（与 {@code protobuf-mapping} 插件生成的格式同构）。
     * <p>
     * 刻意不写注释：映射文件由 {@code ProtobufMappingPool} 解析，而仓库里踩过
     * "XML 注释里出现连续两个减号导致解析失败"（见 {@code game-platform/engine/copilot-instructions.md}）
     * —— 少写注释就少一个踩点。
     */
    public static String mappingXml() {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<Mapping>\n"
                + "  <File file=\"" + PROTO_FILE_NAME + "\" package=\"" + PACKAGE + "\">\n"
                + "    <req  cmd=\"" + CMD + "\" message=\"TestRequest\" />\n"
                + "    <resp cmd=\"" + CMD + "\" message=\"TestResponse\" />\n"
                + "  </File>\n"
                + "</Mapping>\n";
    }

    /**
     * 把测试样例写进目录（幂等：同名文件直接覆盖）。
     *
     * @param dir 目标目录；不存在时创建
     * @return 写好的描述符集文件路径（引擎读的是<b>目录</b>，返回值主要给日志与断言用）
     */
    public static Path write(Path dir) throws IOException {
        Files.createDirectories(dir);
        Path descriptorSet = dir.resolve(DESCRIPTOR_SET_FILE);
        Files.write(descriptorSet, descriptorSetBytes());
        Files.write(dir.resolve(MAPPING_FILE), mappingXml().getBytes(StandardCharsets.UTF_8));
        return descriptorSet;
    }

    /**
     * 把测试样例写进构建目录 {@code target/xt-wire-fixture}（字节级用例用它，路径稳定、便于人工查看）。
     *
     * @return 测试样例目录
     */
    public static Path writeDefault() throws IOException {
        Path dir = Paths.get("target", "xt-wire-fixture");
        write(dir);
        return dir;
    }

    /**
     * 把测试样例装进两个进程级池，并<b>自检</b>。
     * <p>
     * 自检不是多余的：装不上时后面每条断言都会因为"查不到类名"而失败，看起来像协议问题，
     * 实际是用例测试样例没装上（这个坑在 windowbench 侧真踩过）。
     *
     * @param dir 已经写好测试样例的目录
     */
    public static void loadIntoPools(Path dir) {
        ProtobufDescriptorPool.instance.loadFiles(dir.toString());
        ProtobufMappingPool.instance.loadFiles(dir.resolve(MAPPING_FILE).toString());
        requireLoaded();
    }

    /** 自检：两个池里都能查到本测试样例的条目。 */
    public static void requireLoaded() {
        if (ProtobufDescriptorPool.instance.getDescriptor(RESPONSE_CLASS) == null) {
            throw new IllegalStateException("描述符池没加载上 " + RESPONSE_CLASS + "（夹具没装上？）");
        }
        if (!REQUEST_CLASS.equals(
                ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.REQUEST, CMD))) {
            throw new IllegalStateException("映射池没加载上 cmd=" + CMD + " 的上行消息");
        }
        if (!RESPONSE_CLASS.equals(
                ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.RESPONSE, CMD))) {
            throw new IllegalStateException("映射池没加载上 cmd=" + CMD + " 的下行消息");
        }
    }

    private static FieldDescriptorProto int32Field(String name, int number) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
                .setType(FieldDescriptorProto.Type.TYPE_INT32)
                .setJsonName(name)
                .build();
    }

    private static FieldDescriptorProto stringField(String name, int number) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
                .setType(FieldDescriptorProto.Type.TYPE_STRING)
                .setJsonName(name)
                .build();
    }
}
