package com.zyd.game.tools.protogen;

import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 把解析结果写成两种产物：{@code .ds} 与 cmd 映射 {@code .xml}。
 *
 * <h2>输出是可重复的（这是能当守卫用的前提）</h2>
 * 同一份 {@code .proto} + 同一个 protoc 版本，重跑必须逐字节相同，否则 {@code --check}
 * 会在没改协议时也报「不一致」，守卫立刻失去意义。为此：
 * <ul>
 *   <li>{@code .ds}：清空 {@code source_code_info} 后再序列化（注释不参与产物）；</li>
 *   <li>{@code .xml}：手写字符串拼接，不引 DOM —— 解析器的缩进、属性顺序、自闭合写法都不可控；</li>
 *   <li>属性顺序固定为 {@code cmd} / {@code message} / {@code kind} / {@code desc}，
 *       其中 {@code kind="push"} 放在 {@code message} 之后：仓库里既有的契约用例用
 *       「{@code cmd} 紧跟 {@code message}」的正则抽条目，插在前面会让它们全部失配。</li>
 * </ul>
 *
 * <p>
 * 文件统一 UTF-8（无 BOM）+ {@code \n}：Windows 上默认的 {@code \r\n} 会让
 * {@code --check} 在 Linux 构建机上永远不一致。
 */
final class ProtoArtifactWriter {

    /** 一次生成的完整计划：两条产物路径与各自的期望内容。 */
    static final class Plan {

        final Path dsPath;

        final byte[] dsBytes;

        /** 没有 cmd 标签（纯 gRPC 协议面）时为 {@code null}：只产出 {@code .ds}。 */
        final Path mappingPath;

        final String mappingXml;

        private Plan(Path dsPath, byte[] dsBytes, Path mappingPath, String mappingXml) {
            this.dsPath = dsPath;
            this.dsBytes = dsBytes;
            this.mappingPath = mappingPath;
            this.mappingXml = mappingXml;
        }
    }

    private ProtoArtifactWriter() {
    }

    /**
     * 计算产物路径与内容（不写盘）。
     *
     * @param spec         解析结果
     * @param raw          带 source info 的原始描述符集
     * @param platformRoot game-platform 根目录（解析文件头 {@code @ds-out} 的相对路径用）
     */
    static Plan plan(ProtoSpec spec, FileDescriptorSet raw, Path platformRoot) {
        Path dsPath = spec.dsOutRelative != null
                ? platformRoot.resolve(spec.dsOutRelative).normalize()
                : spec.protoDir.resolve("ds").resolve(spec.stem() + ".ds");
        byte[] dsBytes = descriptorBytes(raw);
        if (!spec.hasEntries()) {
            return new Plan(dsPath, dsBytes, null, null);
        }
        String fileName = spec.mappingFileName != null ? spec.mappingFileName : spec.stem() + ".xml";
        Path mappingPath = spec.protoDir.resolve("mapping").resolve(fileName);
        return new Plan(dsPath, dsBytes, mappingPath, renderMapping(spec));
    }

    /** 清空每个文件的 {@code source_code_info} 后重新序列化。 */
    static byte[] descriptorBytes(FileDescriptorSet raw) {
        FileDescriptorSet.Builder builder = FileDescriptorSet.newBuilder();
        for (FileDescriptorProto file : raw.getFileList()) {
            builder.addFile(file.toBuilder().clearSourceCodeInfo().build());
        }
        return builder.build().toByteArray();
    }

    static String renderMapping(ProtoSpec spec) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sb.append("<!--\n");
        sb.append("    由 game-platform/tools/proto-gen 依据 .proto 里的 @req / @req-oneway / @resp / @push\n");
        sb.append("    注释生成，请勿手改：改协议后重新运行 proto-gen（用法见 game-platform/proto/README.md）。\n");
        sb.append("-->\n");
        sb.append("<ProtoMapping>\n");
        sb.append("  <File file=\"").append(escape(spec.descriptorFileName))
                .append("\" package=\"").append(escape(spec.packageName)).append("\">\n");
        for (ProtoSpec.Entry entry : spec.entries) {
            if (entry.kind == ProtoSpec.Kind.REQUEST || entry.kind == ProtoSpec.Kind.REQUEST_ONEWAY) {
                appendEntry(sb, entry);
            }
        }
        for (ProtoSpec.Entry entry : spec.entries) {
            if (entry.kind == ProtoSpec.Kind.RESPONSE || entry.kind == ProtoSpec.Kind.PUSH) {
                appendEntry(sb, entry);
            }
        }
        sb.append("  </File>\n");
        sb.append("</ProtoMapping>\n");
        return sb.toString();
    }

    private static void appendEntry(StringBuilder sb, ProtoSpec.Entry entry) {
        sb.append("    <").append(entry.kind.xmlTag())
                .append(" cmd=\"").append(escape(entry.cmd))
                .append("\" message=\"").append(escape(entry.message)).append('"');
        if (entry.kind == ProtoSpec.Kind.PUSH) {
            sb.append(" kind=\"push\"");
        }
        if (!entry.desc.isEmpty()) {
            sb.append(" desc=\"").append(escape(entry.desc)).append('"');
        }
        sb.append("/>\n");
    }

    private static String escape(String value) {
        StringBuilder sb = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '&':
                    sb.append("&amp;");
                    break;
                case '<':
                    sb.append("&lt;");
                    break;
                case '>':
                    sb.append("&gt;");
                    break;
                case '"':
                    sb.append("&quot;");
                    break;
                default:
                    sb.append(c);
                    break;
            }
        }
        return sb.toString();
    }

    /** 写盘；自动建父目录。 */
    static void write(Plan plan) throws IOException {
        Path dsParent = plan.dsPath.toAbsolutePath().getParent();
        if (dsParent != null) {
            Files.createDirectories(dsParent);
        }
        Files.write(plan.dsPath, plan.dsBytes);
        if (plan.mappingPath != null) {
            Path mappingParent = plan.mappingPath.toAbsolutePath().getParent();
            if (mappingParent != null) {
                Files.createDirectories(mappingParent);
            }
            Files.write(plan.mappingPath, plan.mappingXml.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** 比对磁盘与期望内容，返回差异描述（空表示一致）。 */
    static List<String> check(Plan plan) {
        List<String> diffs = new ArrayList<>(2);
        compare(plan.dsPath, plan.dsBytes, diffs);
        if (plan.mappingPath != null) {
            compare(plan.mappingPath, plan.mappingXml.getBytes(StandardCharsets.UTF_8), diffs);
        }
        return diffs;
    }

    private static void compare(Path path, byte[] expected, List<String> diffs) {
        if (!Files.isRegularFile(path)) {
            diffs.add("缺少文件: " + path);
            return;
        }
        try {
            byte[] actual = Files.readAllBytes(path);
            if (!Arrays.equals(actual, expected)) {
                diffs.add("内容不一致: " + path + "（磁盘 " + actual.length + " 字节，期望 "
                        + expected.length + " 字节）");
            }
        } catch (IOException e) {
            diffs.add("读不了 " + path + ": " + e.getMessage());
        }
    }
}
