package com.zyd.game.tools.protogen;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 一份 {@code .proto} 的解析结果：文件级指令（映射文件名、{@code .ds} 输出路径）与
 * 顶层 message 上的 cmd 标签。
 * <p>
 * 这是纯数据对象，不做校验：标签是否成对、cmd 是否重号由 {@link ProtoValidator} 判断。
 * 分成两步是因为「解析」与「跨文件校验」看到的信息范围不同 —— 重号只有把全部文件读完才知道。
 */
final class ProtoSpec {

    /** 协议标签种类。同一个 message 只能有一种。 */
    enum Kind {
        /** 上行请求，要求同 cmd 有下行回包。 */
        REQUEST("req"),
        /** 上行请求，明确没有回包。 */
        REQUEST_ONEWAY("req"),
        /** 请求对应的下行回包。 */
        RESPONSE("resp"),
        /** 服务端主动推送：没有对应请求，但仍落在下行表里。 */
        PUSH("resp");

        private final String xmlTag;

        Kind(String xmlTag) {
            this.xmlTag = xmlTag;
        }

        /** 写进映射 XML 时使用的元素名（{@code req} 或 {@code resp}）。 */
        String xmlTag() {
            return xmlTag;
        }
    }

    /** 一条 cmd 映射记录。 */
    static final class Entry {

        final Kind kind;

        final String cmd;

        final String message;

        final String desc;

        Entry(Kind kind, String cmd, String message, String desc) {
            this.kind = kind;
            this.cmd = cmd;
            this.message = message;
            this.desc = desc;
        }
    }

    /** 一个字段：(message, name, number, type)。 */
    record Field(String message, String name, int number, String type) {
    }

    final Path protoFile;

    final Path protoDir;

    final List<Entry> entries = new ArrayList<>();

    /** 所有 message（含嵌套、不含 protoc 生成的 map-entry）的字段，供字段号基线校验用。 */
    final List<Field> fields = new ArrayList<>();

    /** 描述符里记录的文件名（{@code user_messages.proto}），映射 XML 的 {@code file} 属性用它。 */
    String descriptorFileName = "";

    String packageName = "";

    String syntax = "";

    boolean hasService;

    /** 文件头 {@code @mapping} 指定的映射文件名；{@code null} 表示用默认的「协议文件名.xml」。 */
    String mappingFileName;

    /** 文件头 {@code @ds-out} 指定的产物路径（相对 game-platform 根）；{@code null} 表示默认目录。 */
    String dsOutRelative;

    ProtoSpec(Path protoFile, Path protoDir) {
        this.protoFile = protoFile;
        this.protoDir = protoDir;
        this.descriptorFileName = protoFile.getFileName().toString();
    }

    /** 协议文件名去掉 {@code .proto} 后缀，用于默认的 {@code .ds} 与映射文件名。 */
    String stem() {
        String name = protoFile.getFileName().toString();
        return name.endsWith(".proto") ? name.substring(0, name.length() - ".proto".length()) : name;
    }

    boolean hasEntries() {
        return !entries.isEmpty();
    }
}
