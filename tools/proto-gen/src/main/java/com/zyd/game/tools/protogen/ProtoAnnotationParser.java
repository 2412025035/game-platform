package com.zyd.game.tools.protogen;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.SourceCodeInfo;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 从 {@code .proto} 的注释里读出协议标签。
 *
 * <h2>为什么读 protoc 的 SourceCodeInfo，而不是自己正则扫文本</h2>
 * 「这条注释属于哪个 message」在文本层面没有可靠答案：注释与 message 之间夹了空行时，
 * protoc 会把它归入 detached comments（不再是该 message 的 leading comments）。
 * 自己扫文本要么把跨空行的注释错认给下一个 message，要么得重新实现一遍 proto 的词法。
 * 所以这里让 protoc 做语法解析，本类只消费它的 {@code source_code_info}：
 * <ul>
 *   <li>顶层 message 的注释路径是 {@code [4, messageIndex]}；</li>
 *   <li>字段、嵌套 message、enum、service 的路径更长，这些位置出现协议标签一律报错；</li>
 *   <li>文件头指令（{@code @mapping} / {@code @ds-out}）只认第一条声明之前的注释，
 *       这段直接读原文件 —— 它们不属于任何 message，protoc 会把它们挂在 file 级位置，
 *       按路径过滤反而更绕。</li>
 * </ul>
 *
 * <p>
 * 解析不抛异常：所有问题收集进 {@code problems}，由调用方一次性打印。
 * 这样一次运行就能看到「漏回包 + cmd 写错 + 说明里有连续减号」全部三类错误。
 */
final class ProtoAnnotationParser {

    private static final String MAPPING = "@mapping";

    private static final String DS_OUT = "@ds-out";

    private ProtoAnnotationParser() {
    }

    /**
     * 解析一份协议。
     *
     * @param protoFile  {@code .proto} 源文件（读文件头指令用）
     * @param protoDir   protoc 的 {@code --proto_path} 目录
     * @param descriptor protoc 产出的该文件描述符（含 {@code source_code_info}）
     * @param problems   问题收集器
     */
    static ProtoSpec parse(Path protoFile, Path protoDir, FileDescriptorProto descriptor,
                           List<ProtoProblem> problems) {
        ProtoSpec spec = new ProtoSpec(protoFile, protoDir);
        spec.descriptorFileName = descriptor.getName();
        spec.packageName = descriptor.getPackage();
        spec.syntax = descriptor.getSyntax();
        spec.hasService = descriptor.getServiceCount() > 0;

        if (!protoFile.getFileName().toString().equals(descriptor.getName())) {
            problems.add(new ProtoProblem(protoFile.toString(), "描述符里的文件名是 "
                    + descriptor.getName() + "，与源文件名不一致；protoc 必须以 "
                    + protoFile.getFileName() + " 作为输入（--proto_path 指向它所在目录）"));
        }
        if (descriptor.getPackage().isEmpty()) {
            problems.add(new ProtoProblem(protoFile.toString(),
                    "缺少 package 声明：映射 XML 里的消息全名是 package + '.' + message，没有它无法生成"));
        }

        parseHeaderDirectives(protoFile, spec, problems);
        parseMessageDirectives(descriptor, spec, problems);
        collectFields(descriptor, spec);
        return spec;
    }

    /** 采集所有 message 的字段（嵌套 message 记为 {@code Outer.Inner}；跳过 protoc 生成的 map-entry）。 */
    private static void collectFields(FileDescriptorProto descriptor, ProtoSpec spec) {
        for (DescriptorProto message : descriptor.getMessageTypeList()) {
            collectMessageFields(message, message.getName(), spec);
        }
    }

    private static void collectMessageFields(DescriptorProto message, String path, ProtoSpec spec) {
        for (FieldDescriptorProto field : message.getFieldList()) {
            spec.fields.add(new ProtoSpec.Field(path, field.getName(), field.getNumber(), typeText(field, message)));
        }
        for (DescriptorProto nested : message.getNestedTypeList()) {
            if (nested.getOptions().getMapEntry()) {
                continue;
            }
            collectMessageFields(nested, path + "." + nested.getName(), spec);
        }
    }

    private static String typeText(FieldDescriptorProto field, DescriptorProto parent) {
        String base = baseType(field, parent);
        if (base.startsWith("map<")) {
            // map 字段在描述符里是 repeated 的合成 message；语义上就是 map 本身，不再加 repeated。
            return base;
        }
        if (field.getLabel() == FieldDescriptorProto.Label.LABEL_REPEATED) {
            return "repeated " + base;
        }
        return base;
    }

    private static String baseType(FieldDescriptorProto field, DescriptorProto parent) {
        switch (field.getType()) {
            case TYPE_MESSAGE: {
                DescriptorProto nested = nestedByName(parent, simpleName(field.getTypeName()));
                if (nested != null && nested.getOptions().getMapEntry()) {
                    FieldDescriptorProto key = nested.getField(0);
                    FieldDescriptorProto value = nested.getField(1);
                    // map 的 key/value 都是标量或外部 message/enum：不再做嵌套 map 查找。
                    return "map<" + baseType(key, null) + "," + baseType(value, null) + ">";
                }
                return "message:" + stripLeadingDot(field.getTypeName());
            }
            case TYPE_ENUM:
                return "enum:" + stripLeadingDot(field.getTypeName());
            default:
                return field.getType().name().substring("TYPE_".length()).toLowerCase(Locale.ROOT);
        }
    }

    private static DescriptorProto nestedByName(DescriptorProto parent, String simpleName) {
        if (parent == null || simpleName.isEmpty()) {
            return null;
        }
        for (DescriptorProto nested : parent.getNestedTypeList()) {
            if (nested.getName().equals(simpleName)) {
                return nested;
            }
        }
        return null;
    }

    private static String simpleName(String typeName) {
        int dot = typeName.lastIndexOf('.');
        return dot < 0 ? typeName : typeName.substring(dot + 1);
    }

    private static String stripLeadingDot(String typeName) {
        return typeName.startsWith(".") ? typeName.substring(1) : typeName;
    }

    private static void parseHeaderDirectives(Path file, ProtoSpec spec, List<ProtoProblem> problems) {
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            problems.add(new ProtoProblem(file.toString(), "读不了源文件: " + e.getMessage()));
            return;
        }
        boolean inBlockComment = false;
        boolean first = true;
        for (String raw : lines) {
            String line = raw;
            if (first) {
                first = false;
                if (!line.isEmpty() && line.charAt(0) == '\uFEFF') {
                    line = line.substring(1);
                }
            }
            String trimmed = line.trim();
            if (inBlockComment) {
                if (trimmed.contains("*/")) {
                    inBlockComment = false;
                }
                continue;
            }
            if (trimmed.isEmpty()) {
                continue;
            }
            if (trimmed.startsWith("//")) {
                parseHeaderDirective(trimmed.substring(2).trim(), file, spec, problems);
                continue;
            }
            if (trimmed.startsWith("/*")) {
                if (!trimmed.contains("*/")) {
                    inBlockComment = true;
                }
                continue;
            }
            // 已经到了第一条声明（syntax / package / import / option / message ...）：
            // 文件级指令只允许写在文件头，后面的不再认。
            break;
        }
    }

    private static void parseHeaderDirective(String content, Path file, ProtoSpec spec,
                                             List<ProtoProblem> problems) {
        if (content.startsWith(MAPPING)) {
            String value = singleArgument(content, MAPPING, file, problems);
            if (value == null) {
                return;
            }
            if (value.indexOf('/') >= 0 || value.indexOf('\\') >= 0 || !value.endsWith(".xml")) {
                problems.add(new ProtoProblem(file.toString(),
                        MAPPING + " 只接受一个文件名（以 .xml 结尾、不带目录）: " + value));
                return;
            }
            spec.mappingFileName = value;
            return;
        }
        if (content.startsWith(DS_OUT)) {
            String value = singleArgument(content, DS_OUT, file, problems);
            if (value == null) {
                return;
            }
            if (value.startsWith("/") || value.startsWith("\\")
                    || value.matches("^[A-Za-z]:.*") || value.contains("..")) {
                problems.add(new ProtoProblem(file.toString(),
                        DS_OUT + " 只接受相对于 game-platform 根的路径（不能是绝对路径、不能含 ..）: " + value));
                return;
            }
            spec.dsOutRelative = value.replace('\\', '/');
            return;
        }
        String token = firstToken(content);
        if (looksLikeMessageTag(token)) {
            problems.add(new ProtoProblem(file.toString(), "文件头注释里不能写消息级标签 " + token
                    + "：它只对紧邻上一行的顶层 message 生效"));
        }
    }

    private static String singleArgument(String content, String directive, Path file,
                                         List<ProtoProblem> problems) {
        String[] parts = content.trim().split("\\s+");
        if (parts.length != 2) {
            problems.add(new ProtoProblem(file.toString(), directive
                    + " 需要且只需要一个参数，例如「" + directive + " <值>」: " + content));
            return null;
        }
        return parts[1];
    }

    private static void parseMessageDirectives(FileDescriptorProto descriptor, ProtoSpec spec,
                                               List<ProtoProblem> problems) {
        SourceCodeInfo info = descriptor.getSourceCodeInfo();
        Map<Integer, SourceCodeInfo.Location> messageLocations = new HashMap<>();
        for (SourceCodeInfo.Location location : info.getLocationList()) {
            List<Integer> path = location.getPathList();
            if (path.size() == 2 && path.get(0) == 4) {
                messageLocations.put(path.get(1), location);
                continue;
            }
            if (path.size() <= 1) {
                // 文件级位置（syntax / package / options）：文件头指令的落点，不在这里判错。
                continue;
            }
            String text = location.getLeadingComments() + "\n" + joinedDetached(location);
            if (containsMessageTag(text)) {
                problems.add(new ProtoProblem(spec.protoFile.toString(),
                        "协议标签只能写在顶层 message 的上一行，这里出现在 " + path
                                + " 附近的注释里（字段 / 嵌套 message / enum / service 都不支持）"));
            }
        }

        for (int i = 0; i < descriptor.getMessageTypeCount(); i++) {
            String messageName = descriptor.getMessageType(i).getName();
            SourceCodeInfo.Location location = messageLocations.get(i);
            if (location == null) {
                continue;
            }
            if (location.getLeadingDetachedCommentsCount() > 0 && containsMessageTag(joinedDetached(location))) {
                problems.add(new ProtoProblem(spec.protoFile.toString(), "message " + messageName
                        + " 的协议标签与 message 之间有空行：标签必须紧贴 message 上一行"
                        + "（中间夹空行时 protoc 会把它归入 detached comments）"));
                continue;
            }
            if (!location.hasLeadingComments()) {
                continue;
            }
            List<ProtoSpec.Entry> parsed = new ArrayList<>(1);
            for (String line : location.getLeadingComments().split("\n")) {
                ProtoSpec.Entry entry = parseMessageDirectiveLine(line.trim(), messageName, spec, problems);
                if (entry != null) {
                    parsed.add(entry);
                }
            }
            if (parsed.size() > 1) {
                problems.add(new ProtoProblem(spec.protoFile.toString(), "message " + messageName
                        + " 上有 " + parsed.size() + " 个协议标签：一个 message 只能声明一种方向，"
                        + "上下行请分成两个 message"));
                continue;
            }
            if (!parsed.isEmpty()) {
                spec.entries.add(parsed.get(0));
            }
        }
    }

    private static ProtoSpec.Entry parseMessageDirectiveLine(String line, String messageName,
                                                             ProtoSpec spec, List<ProtoProblem> problems) {
        if (!line.startsWith("@")) {
            return null;
        }
        int ws = indexOfWhitespace(line);
        String head = ws < 0 ? line : line.substring(0, ws);
        String rest = ws < 0 ? "" : line.substring(ws + 1).trim();

        ProtoSpec.Kind kind;
        switch (head) {
            case "@req":
                kind = ProtoSpec.Kind.REQUEST;
                break;
            case "@req-oneway":
                kind = ProtoSpec.Kind.REQUEST_ONEWAY;
                break;
            case "@resp":
                kind = ProtoSpec.Kind.RESPONSE;
                break;
            case "@push":
                kind = ProtoSpec.Kind.PUSH;
                break;
            default:
                if (looksLikeMessageTag(head)) {
                    problems.add(new ProtoProblem(spec.protoFile.toString(), "无法识别的协议标签 " + head
                            + "（只允许 @req / @req-oneway / @resp / @push；标签与 cmd 之间要用空格分隔）"));
                }
                return null;
        }
        if (rest.isEmpty()) {
            problems.add(new ProtoProblem(spec.protoFile.toString(),
                    "message " + messageName + " 的标签 " + head + " 缺少 cmd"));
            return null;
        }
        int ws2 = indexOfWhitespace(rest);
        String cmd = ws2 < 0 ? rest : rest.substring(0, ws2);
        String desc = ws2 < 0 ? "" : rest.substring(ws2 + 1).trim();
        if (!cmd.matches("[0-9A-Za-z_]+")) {
            problems.add(new ProtoProblem(spec.protoFile.toString(), "message " + messageName
                    + " 的 cmd 格式非法（只允许数字 / 字母 / 下划线）: " + cmd));
            return null;
        }
        if (desc.contains("--")) {
            problems.add(new ProtoProblem(spec.protoFile.toString(), "message " + messageName
                    + " 的说明里不能出现连续两个减号（它会破坏生成的 XML 注释）: " + desc));
            return null;
        }
        return new ProtoSpec.Entry(kind, cmd, messageName, desc);
    }

    private static int indexOfWhitespace(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.isWhitespace(text.charAt(i))) {
                return i;
            }
        }
        return -1;
    }

    private static String firstToken(String content) {
        String trimmed = content.trim();
        int ws = indexOfWhitespace(trimmed);
        return ws < 0 ? trimmed : trimmed.substring(0, ws);
    }

    private static boolean looksLikeMessageTag(String token) {
        return token.startsWith("@req") || token.startsWith("@resp") || token.startsWith("@push");
    }

    private static boolean containsMessageTag(String comments) {
        for (String line : comments.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("@") && looksLikeMessageTag(firstToken(trimmed))) {
                return true;
            }
        }
        return false;
    }

    private static String joinedDetached(SourceCodeInfo.Location location) {
        StringBuilder sb = new StringBuilder();
        for (String comment : location.getLeadingDetachedCommentsList()) {
            sb.append(comment);
        }
        return sb.toString();
    }
}
