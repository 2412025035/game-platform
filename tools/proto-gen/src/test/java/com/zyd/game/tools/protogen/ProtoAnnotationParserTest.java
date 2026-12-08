package com.zyd.game.tools.protogen;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.SourceCodeInfo;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 注释标签解析的验收：正常标签、普通注释里的干扰文本、空行导致的 detached comments、
 * 嵌套位置、畸形标签、文件头指令。
 *
 * <p>
 * 全部用例都在内存里构造 {@code FileDescriptorProto}，<b>不依赖本机 protoc</b>：
 * 解析逻辑只消费 protoc 的输出结构，测试直接喂结构比「先装 protoc 再跑」更能定位问题，
 * 也让本模块的用例在没装 protoc 的机器上照样能跑。
 */
public class ProtoAnnotationParserTest {

    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    private static final String HEADER = "syntax = \"proto2\";\n"
            + "package com.zyd.game.gameserver.user;\n";

    @Test
    public void parsesReqRespPushAndPlainMessage() throws Exception {
        List<ProtoProblem> problems = new ArrayList<>();
        FileDescriptorProto descriptor = baseDescriptor("user_messages.proto",
                "TestLoginRequest", "TestLoginResponse", "KickOutNotify", "MailEntry")
                .setSourceCodeInfo(SourceCodeInfo.newBuilder()
                        .addLocation(messageLocation(0, " @req 0_0 测试登录上行\n"))
                        .addLocation(messageLocation(1, " @resp 0_0 测试登录下行\n"))
                        .addLocation(messageLocation(2, " @push 0_A 顶号踢下线通知\n"))
                        .addLocation(messageLocation(3, " 列表里的一封邮件，没有协议标签\n")))
                .build();

        ProtoSpec spec = parse("user_messages.proto", HEADER, descriptor, problems);

        assertTrue("不该有问题: " + problems, problems.isEmpty());
        assertEquals(3, spec.entries.size());
        assertEntry(spec.entries.get(0), ProtoSpec.Kind.REQUEST, "0_0", "TestLoginRequest", "测试登录上行");
        assertEntry(spec.entries.get(1), ProtoSpec.Kind.RESPONSE, "0_0", "TestLoginResponse", "测试登录下行");
        assertEntry(spec.entries.get(2), ProtoSpec.Kind.PUSH, "0_A", "KickOutNotify", "顶号踢下线通知");
    }

    @Test
    public void plainCommentMentioningReqIsIgnored() throws Exception {
        List<ProtoProblem> problems = new ArrayList<>();
        FileDescriptorProto descriptor = baseDescriptor("plain.proto", "SomeData")
                .setSourceCodeInfo(SourceCodeInfo.newBuilder()
                        .addLocation(messageLocation(0,
                                " 例如 req=0_0 时不会误匹配；@deprecated 之类的标签也不归本工具管\n")))
                .build();

        ProtoSpec spec = parse("plain.proto", HEADER, descriptor, problems);

        assertTrue("普通说明里的 req= 不能当标签: " + problems, problems.isEmpty());
        assertTrue("不该产出任何 cmd 条目", spec.entries.isEmpty());
    }

    @Test
    public void blankLineBeforeMessageIsRejected() throws Exception {
        List<ProtoProblem> problems = new ArrayList<>();
        SourceCodeInfo.Location detached = SourceCodeInfo.Location.newBuilder()
                .addPath(4).addPath(0)
                .addLeadingDetachedComments(" @req 0_0 上传\n")
                .build();
        FileDescriptorProto descriptor = baseDescriptor("user_messages.proto", "LoginRequest")
                .setSourceCodeInfo(SourceCodeInfo.newBuilder().addLocation(detached))
                .build();

        parse("user_messages.proto", HEADER, descriptor, problems);

        assertOneProblem(problems, "空行");
    }

    @Test
    public void nestedMessageTagIsRejected() throws Exception {
        List<ProtoProblem> problems = new ArrayList<>();
        SourceCodeInfo.Location nested = SourceCodeInfo.Location.newBuilder()
                .addPath(4).addPath(0).addPath(3).addPath(0)
                .setLeadingComments(" @req 0_0 嵌套里写标签\n")
                .build();
        FileDescriptorProto descriptor = baseDescriptor("user_messages.proto", "Outer")
                .setSourceCodeInfo(SourceCodeInfo.newBuilder().addLocation(nested))
                .build();

        parse("user_messages.proto", HEADER, descriptor, problems);

        assertOneProblem(problems, "只能写在顶层 message");
    }

    @Test
    public void malformedTagIsRejected() throws Exception {
        List<ProtoProblem> problems = new ArrayList<>();
        FileDescriptorProto descriptor = baseDescriptor("user_messages.proto", "LoginRequest")
                .setSourceCodeInfo(SourceCodeInfo.newBuilder()
                        .addLocation(messageLocation(0, " @req=0_0 等号不是分隔符\n")))
                .build();

        parse("user_messages.proto", HEADER, descriptor, problems);

        assertOneProblem(problems, "无法识别的协议标签");
    }

    @Test
    public void descWithDoubleDashIsRejected() throws Exception {
        List<ProtoProblem> problems = new ArrayList<>();
        FileDescriptorProto descriptor = baseDescriptor("user_messages.proto", "LoginRequest")
                .setSourceCodeInfo(SourceCodeInfo.newBuilder()
                        .addLocation(messageLocation(0, " @req 0_0 说明里不能有 -- 连续减号\n")))
                .build();

        parse("user_messages.proto", HEADER, descriptor, problems);

        assertOneProblem(problems, "连续两个减号");
    }

    @Test
    public void twoTagsOnOneMessageAreRejected() throws Exception {
        List<ProtoProblem> problems = new ArrayList<>();
        FileDescriptorProto descriptor = baseDescriptor("user_messages.proto", "Both")
                .setSourceCodeInfo(SourceCodeInfo.newBuilder()
                        .addLocation(messageLocation(0, " @req 0_0 上行\n @resp 0_0 下行\n")))
                .build();

        parse("user_messages.proto", HEADER, descriptor, problems);

        assertOneProblem(problems, "2 个协议标签");
    }

    @Test
    public void headerMappingAndDsOutAreParsed() throws Exception {
        List<ProtoProblem> problems = new ArrayList<>();
        String header = "// @mapping user.xml\n"
                + "// @ds-out server-rpc/src/main/resources/rpc/peer/peer.ds\n"
                + "syntax = \"proto3\";\n"
                + "package zyd.rpc.peer.v1;\n";
        FileDescriptorProto descriptor = baseDescriptor("peer.proto", "PeerCallRequest")
                .setSourceCodeInfo(SourceCodeInfo.newBuilder().build())
                .build();

        ProtoSpec spec = parse("peer.proto", header, descriptor, problems);

        assertTrue("不该有问题: " + problems, problems.isEmpty());
        assertEquals("user.xml", spec.mappingFileName);
        assertEquals("server-rpc/src/main/resources/rpc/peer/peer.ds", spec.dsOutRelative);
    }

    @Test
    public void invalidMappingPathIsRejected() throws Exception {
        List<ProtoProblem> problems = new ArrayList<>();
        FileDescriptorProto descriptor = baseDescriptor("user_messages.proto", "LoginRequest")
                .setSourceCodeInfo(SourceCodeInfo.newBuilder().build())
                .build();

        parse("user_messages.proto", "// @mapping ../evil.xml\n" + HEADER, descriptor, problems);

        assertOneProblem(problems, "只接受一个文件名");
    }

    @Test
    public void messageTagInHeaderIsRejected() throws Exception {
        List<ProtoProblem> problems = new ArrayList<>();
        FileDescriptorProto descriptor = baseDescriptor("user_messages.proto", "LoginRequest")
                .setSourceCodeInfo(SourceCodeInfo.newBuilder().build())
                .build();

        parse("user_messages.proto", "// @req 0_0 写错位置\n" + HEADER, descriptor, problems);

        assertOneProblem(problems, "文件头注释里不能写消息级标签");
    }

    private ProtoSpec parse(String fileName, String body, FileDescriptorProto descriptor,
                            List<ProtoProblem> problems) throws IOException {
        Path file = tmp.newFile(fileName).toPath();
        Files.write(file, body.getBytes(StandardCharsets.UTF_8));
        return ProtoAnnotationParser.parse(file, file.getParent(), descriptor, problems);
    }

    private static FileDescriptorProto.Builder baseDescriptor(String fileName, String... messageNames) {
        FileDescriptorProto.Builder builder = FileDescriptorProto.newBuilder()
                .setName(fileName)
                .setPackage("com.zyd.game.gameserver.user")
                .setSyntax("proto2");
        for (String name : messageNames) {
            builder.addMessageType(DescriptorProto.newBuilder().setName(name));
        }
        return builder;
    }

    private static SourceCodeInfo.Location messageLocation(int messageIndex, String leadingComments) {
        return SourceCodeInfo.Location.newBuilder()
                .addPath(4).addPath(messageIndex)
                .setLeadingComments(leadingComments)
                .build();
    }

    private static void assertEntry(ProtoSpec.Entry entry, ProtoSpec.Kind kind, String cmd,
                                    String message, String desc) {
        assertEquals(kind, entry.kind);
        assertEquals(cmd, entry.cmd);
        assertEquals(message, entry.message);
        assertEquals(desc, entry.desc);
    }

    private static void assertOneProblem(List<ProtoProblem> problems, String keyword) {
        assertEquals("应当正好一条问题: " + problems, 1, problems.size());
        assertTrue("问题信息里应包含「" + keyword + "」: " + problems.get(0),
                problems.get(0).toString().contains(keyword));
    }
}
