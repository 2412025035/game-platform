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
 * 自有引擎"泳道负载"用的一份<b>自建</b> protobuf 协议（描述符集合 + cmd 映射）。
 * <p>
 * 它只描述一条消息：{@code bench.lane.BenchLaneRequest{int32 value}} 上行、
 * {@code bench.lane.BenchLaneResponse{int32 value}} 下行，cmd 固定为 {@link #CMD}。
 * 扩展 {@link OwnEngineLaneExtension} 收到请求后回一条 {@code value+1} 的响应。
 *
 * <h2>为什么自建而不是用仓库里的真实产物</h2>
 * <ul>
 * <li><b>基准要自包含</b>：真实产物由 {@code 上游业务服工程} 的 generate-sources 产出，
 * 而 {@code server/} 下那些模块不属于自有工程、将来会被移除；把基准绑上去，等于让"自有引擎能跑多少"
 * 取决于一个会被删掉的模块构建过没有；</li>
 * <li><b>两个池是进程级单例</b>：若复用真实产物的 cmd（例如 {@code 0_0}），要么覆盖真实映射
 * （污染同 JVM 的其它用例，见 {@code game-platform/windowbench/copilot-instructions.md} §八·一），
 * 要么把整份真实产物加载进来。自建测试样例用一个真实产物里<b>不存在</b>的 cmd
 * （{@link #CMD} = {@code B_1}）就避开了这个两难。</li>
 * </ul>
 * 代价是"这条链路的编解码不是真实业务的 schema"—— 但本基准要测的是<b>链路形状</b>
 * （进泳道 → 反序列化 → 业务方法 → 序列化 → 回包），不是某条业务消息的字段解析开销。
 *
 * <h2>字节产物的形状与真实产物同构</h2>
 * 描述符集合是 {@code FileDescriptorSet} 的序列化字节（扩展名 {@code .ds}）；
 * 映射是 {@code protobuf-mapping} 插件格式的 XML。两者都由引擎的
 * {@code ProtobufDescriptorPool.loadFiles} / {@code ProtobufMappingPool.loadFiles} 读取 ——
 * 即引擎侧<b>不做任何特殊处理</b>，所以这份测试样例跑通的路径与真实产物完全一致。
 */
public final class OwnEngineLaneProtocol {

    /**
     * 本测试样例使用的 cmd。
     * <p>
     * 刻意不用真实产物里的 {@code 0_0} / {@code 0_1}：那两个 cmd 在仓库真实映射里有主，
     * 使用它们会让基准与真实产物耦合（见类注释）。
     */
    public static final String CMD = "B_1";

    /** 测试样例的 protobuf 包名。 */
    public static final String PACKAGE = "bench.lane";

    /** 上行消息类名（{@code ProtobufMessage.create} 与映射池用的都是这个全名）。 */
    public static final String REQUEST_CLASS = PACKAGE + ".BenchLaneRequest";

    /** 下行消息类名。 */
    public static final String RESPONSE_CLASS = PACKAGE + ".BenchLaneResponse";

    /** 上下行共用的字段名。 */
    public static final String FIELD_VALUE = "value";

    /**
     * 上行消息里用于凑包体大小的填充字段。
     * <p>
     * 存在的理由：{@code --payload} 是两种负载模式共有的开关，而"包体大小"本身影响吞吐
     * （帧更大、拷贝更多）。心跳模式靠 JSON 补空格凑长度，泳道模式就靠这个字段凑 ——
     * 否则两种模式只能在不同包体大小下比较，差异会被包体大小污染。
     * 扩展侧刻意<b>不读</b>它：它只影响传输与反序列化的字节数。
     */
    public static final String FIELD_FILLER = "filler";

    /** 描述符集合文件名（{@code ProtobufDescriptorPool.loadFiles} 递归读目录里的 {@code .ds}）。 */
    public static final String DESCRIPTOR_SET_FILE = "lane_fixture.ds";

    /** 映射文件名。 */
    public static final String MAPPING_FILE = "lane_fixture_mapping.xml";

    private OwnEngineLaneProtocol() {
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

    /**
     * 描述符集合的字节（{@code .ds} 文件内容）。
     * <p>
     * 手工构造 {@code FileDescriptorProto} 而不是编译 {@code .proto}：不引入 protoc 依赖，
     * 产物就是"protoc 生成的那种字节"，可被同一个池子读取。
     */
    public static byte[] descriptorSetBytes() {
        DescriptorProto request = DescriptorProto.newBuilder()
                .setName("BenchLaneRequest")
                .addField(int32Field(FIELD_VALUE, 1))
                .addField(stringField(FIELD_FILLER, 2))
                .build();
        DescriptorProto response = DescriptorProto.newBuilder()
                .setName("BenchLaneResponse")
                .addField(int32Field(FIELD_VALUE, 1))
                .build();
        FileDescriptorProto file = FileDescriptorProto.newBuilder()
                .setName("bench_lane_fixture.proto")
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
     * 刻意不写 XML 声明之外的注释：映射文件由 {@code ProtobufMappingPool} 解析，
     * 而仓库里踩过"XML 注释里出现连续两个减号导致解析失败"（见
     * {@code game-platform/engine/copilot-instructions.md}）—— 少写注释就少一个踩点。
     */
    public static String mappingXml() {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<Mapping>\n"
                + "  <File file=\"bench_lane_fixture.proto\" package=\"" + PACKAGE + "\">\n"
                + "    <req  cmd=\"" + CMD + "\" message=\"BenchLaneRequest\" />\n"
                + "    <resp cmd=\"" + CMD + "\" message=\"BenchLaneResponse\" />\n"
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
