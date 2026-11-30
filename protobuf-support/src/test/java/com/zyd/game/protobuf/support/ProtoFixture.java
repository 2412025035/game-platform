package com.zyd.game.protobuf.support;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumDescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumValueDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 本模块用例的<b>自包含</b>协议测试样例：一份最小 {@code FileDescriptorSet}（{@code .ds}）
 * 加一份同构的 cmd 映射 XML。
 *
 * <h2>为什么要自己造一份，而不是用仓库里的真实产物</h2>
 * 真实的 {@code .ds} / {@code proto_mapping.xml} 是外部的 上游工程 模块的构建产物，
 * 既不在 classpath 上，也不该让自有模块的用例去依赖一个"最终会被删掉"的模块的输出。
 * 自建测试样例覆盖的是<b>同一套解析路径</b>，但离线可跑、结果确定。
 *
 * <h2>测试样例覆盖的字段类型（每一条都对应一条用例）</h2>
 * <pre>
 *   package test.proto;
 *   enum Kind { NONE = 0; A = 1; B = 2; }
 *   message Inner { int32 id = 1; }
 *   message Outer {
 *     int32        num   = 1;   // 标量：验证 proto3 隐式存在性
 *     string       text  = 2;
 *     Kind         kind  = 3;   // 枚举：验证"读成 int、写按编号"
 *     repeated int32 nums = 4;  // repeated：验证数组/列表两条写入路径
 *     Inner        inner = 5;   // 嵌套消息：验证拷贝语义与 createSubMessage
 *   }
 * </pre>
 *
 * <h2>两个池是进程级单例（写用例前必读）</h2>
 * 描述符池每次 {@code loadFiles} 会<b>替换</b>整张表，映射池则<b>保留</b>旧条目。
 * 所以本测试样例用同一份内容反复加载是安全的（覆盖同名键），但
 * "各用例各造一份协议"会让先加载的那份描述符消失 —— 本模块的用例只共用这一份。
 */
final class ProtoFixture {

    static final String PACKAGE = "test.proto";
    static final String OUTER_CLASS = PACKAGE + ".Outer";
    static final String INNER_CLASS = PACKAGE + ".Inner";
    static final String ENUM_CLASS = PACKAGE + ".Kind";

    static final String CMD = "C_1";
    static final String PROTO_FILE_NAME = "fixture.proto";
    static final String DESCRIPTOR_SET_FILE = "fixture.ds";
    static final String MAPPING_FILE = "fixture_mapping.xml";

    private ProtoFixture() {
    }

    /** 描述符集的字节。 */
    static byte[] descriptorSetBytes() {
        EnumDescriptorProto kind = EnumDescriptorProto.newBuilder()
                .setName("Kind")
                .addValue(enumValue("NONE", 0))
                .addValue(enumValue("A", 1))
                .addValue(enumValue("B", 2))
                .build();
        DescriptorProto inner = DescriptorProto.newBuilder()
                .setName("Inner")
                .addField(field("id", 1, FieldDescriptorProto.Type.TYPE_INT32, null))
                .build();
        DescriptorProto outer = DescriptorProto.newBuilder()
                .setName("Outer")
                .addField(field("num", 1, FieldDescriptorProto.Type.TYPE_INT32, null))
                .addField(field("text", 2, FieldDescriptorProto.Type.TYPE_STRING, null))
                .addField(field("kind", 3, FieldDescriptorProto.Type.TYPE_ENUM, ENUM_CLASS))
                .addField(repeatedField("nums", 4, FieldDescriptorProto.Type.TYPE_INT32, null))
                .addField(field("inner", 5, FieldDescriptorProto.Type.TYPE_MESSAGE, INNER_CLASS))
                .build();
        FileDescriptorProto file = FileDescriptorProto.newBuilder()
                .setName(PROTO_FILE_NAME)
                .setPackage(PACKAGE)
                .setSyntax("proto3")
                .addEnumType(kind)
                .addMessageType(inner)
                .addMessageType(outer)
                .build();
        return FileDescriptorSet.newBuilder().addFile(file).build().toByteArray();
    }

    /** 映射 XML 的内容（与协议构建产物生成的格式同构）。 */
    static String mappingXml(String cmd, String requestMessage, String responseMessage) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<Mapping>\n"
                + "  <File file=\"" + PROTO_FILE_NAME + "\" package=\"" + PACKAGE + "\">\n"
                + "    <req  cmd=\"" + cmd + "\" message=\"" + requestMessage + "\" />\n"
                + "    <resp cmd=\"" + cmd + "\" message=\"" + responseMessage + "\" />\n"
                + "  </File>\n"
                + "</Mapping>\n";
    }

    /** 把测试样例写进目录（幂等）。 */
    static Path write(Path dir) throws IOException {
        Files.createDirectories(dir);
        Files.write(dir.resolve(DESCRIPTOR_SET_FILE), descriptorSetBytes());
        Files.write(dir.resolve(MAPPING_FILE),
                mappingXml(CMD, "Outer", "Outer").getBytes(StandardCharsets.UTF_8));
        return dir;
    }

    /** 把测试样例装进两个进程级池，并自检"真的装上了"。 */
    static void loadIntoPools(Path dir) {
        ProtobufDescriptorPool.instance.loadFiles(dir.toString());
        ProtobufMappingPool.instance.loadFiles(dir.resolve(MAPPING_FILE).toString());
        requireLoaded();
    }

    /**
     * 自检。装不上时后面每条断言都会因为"查不到类名"而失败，看起来像协议问题，
     * 实际是测试样例没装上 —— 这个坑在 windowbench 侧真踩过，所以这里先失败一次。
     */
    static void requireLoaded() {
        if (ProtobufDescriptorPool.instance.getDescriptor(OUTER_CLASS) == null) {
            throw new IllegalStateException("描述符池没加载上 " + OUTER_CLASS + "（夹具没装上？）");
        }
        if (!OUTER_CLASS.equals(
                ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingPool.ProtobufMappingType.REQUEST, CMD))) {
            throw new IllegalStateException("映射池没加载上 cmd=" + CMD + " 的上行消息");
        }
    }

    private static EnumValueDescriptorProto enumValue(String name, int number) {
        return EnumValueDescriptorProto.newBuilder().setName(name).setNumber(number).build();
    }

    private static FieldDescriptorProto field(String name, int number,
                                              FieldDescriptorProto.Type type, String typeName) {
        FieldDescriptorProto.Builder builder = FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
                .setType(type)
                .setJsonName(name);
        if (typeName != null) {
            builder.setTypeName('.' + typeName);
        }
        return builder.build();
    }

    private static FieldDescriptorProto repeatedField(String name, int number,
                                                      FieldDescriptorProto.Type type, String typeName) {
        return field(name, number, type, typeName).toBuilder()
                .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)
                .build();
    }
}
