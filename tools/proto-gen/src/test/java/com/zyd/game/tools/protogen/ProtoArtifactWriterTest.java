package com.zyd.game.tools.protogen;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.DescriptorProtos.SourceCodeInfo;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 产物生成的验收：{@code .ds} 必须被清掉 source info、映射 XML 的格式与属性顺序必须固定、
 * {@code --check} 必须能发现磁盘与期望内容的差异。
 *
 * <p>
 * 断言 XML 的<b>完整文本</b>而不是零散片段：这份文本就是仓库里要提交的产物，
 * 片段断言挡不住「多加了一行注释」或「属性顺序变了」这类会让既有契约用例失配的改动。
 */
public class ProtoArtifactWriterTest {

    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void descriptorBytesDropSourceInfo() throws Exception {
        ProtoArtifactWriter.Plan plan = planOf(specWithEntries());

        FileDescriptorSet parsed = FileDescriptorSet.parseFrom(plan.dsBytes);
        assertEquals(1, parsed.getFileCount());
        assertFalse("入库的 .ds 不能带 source_code_info（否则只改注释也会让产物变二进制）",
                parsed.getFile(0).hasSourceCodeInfo());
        assertEquals("字段本身必须保留", 1, parsed.getFile(0).getMessageTypeCount());
    }

    @Test
    public void mappingXmlHasFixedFormatAndAttributeOrder() throws Exception {
        ProtoArtifactWriter.Plan plan = planOf(specWithEntries());

        String expected = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!--\n"
                + "    由 game-platform/tools/proto-gen 依据 .proto 里的 @req / @req-oneway / @resp / @push\n"
                + "    注释生成，请勿手改：改协议后重新运行 proto-gen（用法见 game-platform/proto/README.md）。\n"
                + "-->\n"
                + "<ProtoMapping>\n"
                + "  <File file=\"user_messages.proto\" package=\"com.zyd.game.gameserver.user\">\n"
                + "    <req cmd=\"0_0\" message=\"TestLoginRequest\" desc=\"登录 &amp; 校验 &lt;x&gt;\"/>\n"
                + "    <resp cmd=\"0_0\" message=\"TestLoginResponse\" desc=\"回包\"/>\n"
                + "    <resp cmd=\"0_A\" message=\"KickOutNotify\" kind=\"push\" desc=\"顶号\"/>\n"
                + "  </File>\n"
                + "</ProtoMapping>\n";
        assertEquals(expected, plan.mappingXml);
        assertFalse("产物不能有 CR", plan.mappingXml.contains("\r"));
        assertFalse("产物不能有 BOM", plan.mappingXml.startsWith("\uFEFF"));
    }

    @Test
    public void writeThenCheckIsCleanAndDetectsTampering() throws Exception {
        ProtoArtifactWriter.Plan plan = planOf(specWithEntries());
        ProtoArtifactWriter.write(plan);

        assertTrue("刚写完必须一致: " + ProtoArtifactWriter.check(plan), ProtoArtifactWriter.check(plan).isEmpty());

        Files.write(plan.mappingPath, "\n<!-- tampered -->\n".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        List<String> diffs = ProtoArtifactWriter.check(plan);
        assertEquals("改过磁盘必须被 --check 发现: " + diffs, 1, diffs.size());
        assertTrue(diffs.get(0).contains(plan.mappingPath.toString()));
    }

    @Test
    public void dsOutOverrideWritesRelativeToPlatformRoot() throws Exception {
        ProtoSpec spec = specWithEntries();
        spec.dsOutRelative = "server-rpc/src/main/resources/rpc/peer/peer.ds";
        Path platformRoot = tmp.newFolder("game-platform").toPath();

        ProtoArtifactWriter.Plan plan = ProtoArtifactWriter.plan(spec, rawDescriptorSet(), platformRoot);

        assertEquals(platformRoot.resolve("server-rpc/src/main/resources/rpc/peer/peer.ds").normalize(),
                plan.dsPath);
    }

    @Test
    public void protoWithoutCmdTagsProducesOnlyDescriptor() throws Exception {
        ProtoSpec spec = new ProtoSpec(tmp.getRoot().toPath().resolve("peer.proto"), tmp.getRoot().toPath());
        spec.descriptorFileName = "peer.proto";
        spec.packageName = "zyd.rpc.peer.v1";

        ProtoArtifactWriter.Plan plan = ProtoArtifactWriter.plan(spec, rawDescriptorSet(), tmp.getRoot().toPath());

        assertNull(plan.mappingPath);
        assertNull(plan.mappingXml);
        assertEquals(tmp.getRoot().toPath().resolve("ds").resolve("peer.ds"), plan.dsPath);
    }

    private ProtoArtifactWriter.Plan planOf(ProtoSpec spec) {
        return ProtoArtifactWriter.plan(spec, rawDescriptorSet(), tmp.getRoot().toPath());
    }

    private ProtoSpec specWithEntries() {
        ProtoSpec spec = new ProtoSpec(tmp.getRoot().toPath().resolve("user_messages.proto"),
                tmp.getRoot().toPath());
        spec.descriptorFileName = "user_messages.proto";
        spec.packageName = "com.zyd.game.gameserver.user";
        spec.entries.add(new ProtoSpec.Entry(ProtoSpec.Kind.REQUEST, "0_0", "TestLoginRequest",
                "登录 & 校验 <x>"));
        spec.entries.add(new ProtoSpec.Entry(ProtoSpec.Kind.RESPONSE, "0_0", "TestLoginResponse", "回包"));
        spec.entries.add(new ProtoSpec.Entry(ProtoSpec.Kind.PUSH, "0_A", "KickOutNotify", "顶号"));
        return spec;
    }

    private static FileDescriptorSet rawDescriptorSet() {
        FileDescriptorProto file = FileDescriptorProto.newBuilder()
                .setName("user_messages.proto")
                .setPackage("com.zyd.game.gameserver.user")
                .setSyntax("proto2")
                .addMessageType(DescriptorProto.newBuilder().setName("TestLoginRequest"))
                .setSourceCodeInfo(SourceCodeInfo.newBuilder()
                        .addLocation(SourceCodeInfo.Location.newBuilder()
                                .addPath(4).addPath(0)
                                .setLeadingComments(" @req 0_0 登录\n")))
                .build();
        return FileDescriptorSet.newBuilder().addFile(file).build();
    }
}
