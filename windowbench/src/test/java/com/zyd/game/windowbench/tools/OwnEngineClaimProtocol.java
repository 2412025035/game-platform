package com.zyd.game.windowbench.tools;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 自有引擎基准用的<b>"测试登录"</b>协议测试样例：一条请求 + 一条带凭证的响应。
 *
 * <h2>它解决什么问题（D7）</h2>
 * UDP 通道在引擎侧是"<b>未认领就什么都不通</b>"（连心跳都被整包丢弃，见 engine 文档 §二十·九）。
 * 而凭证必须由<b>可靠通道</b>上的业务登录签发（{@code ServerContext.completeLogin}）。
 * 所以 UDP 基准必须先有一条可靠通道：本测试样例就是那条通道上的"登录"消息 ——
 * 基准连上 TCP，发一条 {@link #CMD}，拿回 16 字节凭证（hex 字符串），再拿它去 UDP 上认领。
 *
 * <h2>为什么凭证用 hex 字符串而不是 {@code bytes} 字段</h2>
 * 客户端要把它原样写入 22 字节的认领帧，所以"取出来的东西"必须与"线上字节"一致。
 * hex 是<b>双射</b>（16 字节 ↔ 32 个字符）且不依赖任何字节数组的读法 ——
 * 用 {@code bytes} 字段则要依赖"这个包装库的 {@code getValue} 到底返回什么类型"，
 * 而那个不确定性的代价是"认领永远 BAD_TOKEN"（两端看起来都正常）。
 * 判据：{@code HexFormat} 在 JDK 17+ 自带，编解码各一行。
 *
 * <h2>为什么自建而不是复用真实产物</h2>
 * 与 {@link OwnEngineLaneProtocol} 同一个理由：基准要自包含，而真实产物由
 * {@code 上游业务服工程}（不属于自有工程、将来会被移除）的 generate-sources 产出。
 * 这里用一个真实产物里<b>不存在</b>的 cmd（{@link #CMD} = {@code B_2}），
 * 与泳道测试样例的 {@code B_1} 并列，两者可以同时加载（不同包名、不同 {@code .ds} 文件）。
 *
 * <h2>字节产物的形状与真实产物同构</h2>
 * 描述符集合是 {@code FileDescriptorSet} 的序列化字节（{@code .ds}），映射是
 * {@code protobuf-mapping} 插件格式的 XML —— 引擎侧<b>不做任何特殊处理</b>。
 */
public final class OwnEngineClaimProtocol {

    /** 本测试样例使用的 cmd（与泳道测试样例的 {@code B_1} 并列，互不冲突）。 */
    public static final String CMD = "B_2";

    /** 测试样例的 protobuf 包名。 */
    public static final String PACKAGE = "bench.claim";

    /** 上行消息类名（{@code ProtobufMessage.create} 与映射池用的都是这个全名）。 */
    public static final String REQUEST_CLASS = PACKAGE + ".BenchClaimRequest";

    /** 下行消息类名。 */
    public static final String RESPONSE_CLASS = PACKAGE + ".BenchClaimResponse";

    /** 上行消息里的一个无用字段：只为让包体非空（零字节的 protobuf 载荷会掩盖"根本没编码"这类错误）。 */
    public static final String FIELD_VALUE = "value";

    /** 下行消息里承载凭证的字段（16 字节的 hex 文本）。 */
    public static final String FIELD_TICKET = "ticket";

    /** 描述符集合文件名（{@code ProtobufDescriptorPool.loadFiles} 递归读目录里的 {@code .ds}）。 */
    public static final String DESCRIPTOR_SET_FILE = "claim_fixture.ds";

    /** 映射文件名。 */
    public static final String MAPPING_FILE = "claim_fixture_mapping.xml";

    /** 凭证的字节数（与引擎侧 {@code UdpClaimRegistry.TOKEN_BYTES} 一致；hex 文本长度 = 它的 2 倍）。 */
    public static final int TOKEN_BYTES = 16;

    private OwnEngineClaimProtocol() {
    }

    /**
     * 把测试样例写进目录（幂等：同名文件直接覆盖）。
     *
     * @param dir 目标目录；不存在时创建
     * @return 写好的描述符集合文件路径（引擎侧读的是目录，这个返回值主要给日志与断言用）
     */
    public static Path writeFixture(Path dir) throws IOException {
        Files.createDirectories(dir);
        Path descriptorSet = dir.resolve(DESCRIPTOR_SET_FILE);
        Files.write(descriptorSet, descriptorSetBytes());
        Files.write(dir.resolve(MAPPING_FILE), mappingXml().getBytes(StandardCharsets.UTF_8));
        return descriptorSet;
    }

    /** 描述符集合的字节（{@code .ds} 文件内容）。 */
    public static byte[] descriptorSetBytes() {
        DescriptorProto request = DescriptorProto.newBuilder()
                .setName("BenchClaimRequest")
                .addField(int32Field(FIELD_VALUE, 1))
                .build();
        DescriptorProto response = DescriptorProto.newBuilder()
                .setName("BenchClaimResponse")
                .addField(stringField(FIELD_TICKET, 1))
                .build();
        FileDescriptorProto file = FileDescriptorProto.newBuilder()
                .setName("bench_claim_fixture.proto")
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
     * 刻意不写 XML 注释：仓库里踩过"XML 注释里出现连续两个减号导致解析失败"
     * （见 {@code game-platform/engine/copilot-instructions.md}）—— 少写注释就少一个踩点。
     */
    public static String mappingXml() {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<Mapping>\n"
                + "  <File file=\"bench_claim_fixture.proto\" package=\"" + PACKAGE + "\">\n"
                + "    <req  cmd=\"" + CMD + "\" message=\"BenchClaimRequest\" />\n"
                + "    <resp cmd=\"" + CMD + "\" message=\"BenchClaimResponse\" />\n"
                + "  </File>\n"
                + "</Mapping>\n";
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
