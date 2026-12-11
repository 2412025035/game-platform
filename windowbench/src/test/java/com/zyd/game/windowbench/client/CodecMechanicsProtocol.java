package com.zyd.game.windowbench.client;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * <b>自有的 proto 测试夹具</b>：在用例里<b>用代码生成</b>一份 {@code .ds} 描述符集合与
 * {@code proto_mapping.xml}，用于覆盖 {@link PbCodec} 的<b>机制</b>（编码/解码/缓冲复用/失败快速）。
 *
 * <p><b>为什么需要它</b>：真实协议产物由外部业务服工程的 {@code generate-sources} 产出，
 * 不在任何 jar 里。纯 {@code game-platform/} 检出时它不存在，于是所有依赖真实产物的用例都被
 * {@link ProtoFixtures#assumeProtoAssetsAvailable()} 跳过 —— 结果是 {@code PbCodec} 的核心逻辑
 * 在自包含检出下<b>零覆盖</b>，改坏了也没人发现（T07 的判据是「无外部产物时可构建且有覆盖」）。
 *
 * <p><b>它不替代真实产物</b>：本夹具只证明「代码按描述符与映射正确工作」，
 * 证明不了「字节与线上协议一致」。后者只能由需要外部产物的契约用例覆盖（见 {@link PbCodecTest}）。
 * 两类用例的分工必须保持：机制用例永远跑，契约用例缺产物时显式 skipped。
 *
 * <p><b>为什么用代码生成而不是放二进制文件</b>：二进制 {@code .ds} 进了仓库就没人敢改
 * （看不出内容、diff 不可读）。用 {@code DescriptorProtos} 现造的好处是字段与命令都写在源码里，
 * 改一行就是改协议，评审与 diff 都能读懂。
 *
 * <p><b>包名与 cmd 前缀刻意与真实协议区分</b>（{@code bench.codec.fixture} / {@code 9_x}）：
 * 两个池都是进程级单例，若与真实 cmd 撞上，加载顺序就会决定谁生效，那种失败极难归因。
 *
 * <p><b>并发</b>：无状态工具类；{@link #writeFixture(Path)} 每次覆盖写同名文件，可重复调用。
 */
public final class CodecMechanicsProtocol {

    /** 夹具的 proto 包名（与真实业务协议区分，避免描述符池里同名类型）。 */
    public static final String PACKAGE = "bench.codec.fixture";

    /** 夹具的 proto 文件名（会写进映射 XML 的 {@code file} 属性）。 */
    public static final String PROTO_FILE = "bench_codec_fixture.proto";

    /** 描述符集合文件名。 */
    public static final String DESCRIPTOR_SET_FILE = "bench_codec_fixture.ds";

    /** 映射文件名。 */
    public static final String MAPPING_FILE = "bench_codec_fixture_mapping.xml";

    /** 往返用例用的命令字：有请求也有应答。 */
    public static final String CMD_ROUND_TRIP = "9_0";

    /** 大小写敏感性用例：只有大写这一条在映射里。 */
    public static final String CMD_UPPER_ONLY = "9_A";

    /** 请求消息名（带包名后即是全限定名）。 */
    public static final String REQUEST_MESSAGE = "BenchMechanicRequest";

    /** 应答消息名。 */
    public static final String RESPONSE_MESSAGE = "BenchMechanicResponse";

    /** 请求字段：字符串。 */
    public static final String FIELD_TEXT = "text";

    /** 请求字段：int32。 */
    public static final String FIELD_ZONE_ID = "zoneId";

    /** 应答字段：int32 结论码。 */
    public static final String FIELD_RESULT = "resultConst";

    /** 应答字段：int64。 */
    public static final String FIELD_USER_ID = "userId";

    /** 应答字段：字符串。 */
    public static final String FIELD_MESSAGE = "resultMsg";

    private CodecMechanicsProtocol() {
    }

    /**
     * 把夹具写进目录（幂等：同名文件直接覆盖）。
     *
     * @param dir 目标目录；不存在时创建
     * @return 写好的描述符集合文件路径
     * @throws IOException 写文件失败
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
                .setName(REQUEST_MESSAGE)
                .addField(stringField(FIELD_TEXT, 1))
                .addField(int32Field(FIELD_ZONE_ID, 2))
                .build();
        DescriptorProto response = DescriptorProto.newBuilder()
                .setName(RESPONSE_MESSAGE)
                .addField(int32Field(FIELD_RESULT, 1))
                .addField(int64Field(FIELD_USER_ID, 2))
                .addField(stringField(FIELD_MESSAGE, 3))
                .build();
        FileDescriptorProto file = FileDescriptorProto.newBuilder()
                .setName(PROTO_FILE)
                .setPackage(PACKAGE)
                .setSyntax("proto3")
                .addMessageType(request)
                .addMessageType(response)
                .build();
        return FileDescriptorSet.newBuilder().addFile(file).build().toByteArray();
    }

    /**
     * cmd 映射的 XML 内容（与 {@code protobuf-mapping} 插件生成的格式同构）。
     *
     * <p>刻意不写 XML 注释：仓库里踩过「XML 注释里出现连续两个减号导致解析失败」。
     */
    public static String mappingXml() {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<Mapping>\n"
                + "  <File file=\"" + PROTO_FILE + "\" package=\"" + PACKAGE + "\">\n"
                + "    <req  cmd=\"" + CMD_ROUND_TRIP + "\" message=\"" + REQUEST_MESSAGE + "\" />\n"
                + "    <resp cmd=\"" + CMD_ROUND_TRIP + "\" message=\"" + RESPONSE_MESSAGE + "\" />\n"
                + "    <req  cmd=\"" + CMD_UPPER_ONLY + "\" message=\"" + REQUEST_MESSAGE + "\" />\n"
                + "    <resp cmd=\"" + CMD_UPPER_ONLY + "\" message=\"" + RESPONSE_MESSAGE + "\" />\n"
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

    private static FieldDescriptorProto int64Field(String name, int number) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
                .setType(FieldDescriptorProto.Type.TYPE_INT64)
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
