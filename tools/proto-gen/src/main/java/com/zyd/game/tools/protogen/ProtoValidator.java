package com.zyd.game.tools.protogen;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 协议标签的校验：单文件内的成对关系、跨文件的 cmd 重号、字段号基线（S3 门禁）与 cmd 号段表登记。
 *
 * <h2>为什么重号必须在生成期挡</h2>
 * 运行期 {@code ProtobufMappingPool} 对同一个 cmd 是「后写覆盖先写」且<b>不报错</b>：
 * 两份协议用了同一个 cmd 时，后加载的那份会静默接管，症状是「某条命令的请求被当成另一条处理」
 * 或者「回包类型对不上、客户端读到空字段」。这类故障在日志里看不出任何异常，
 * 只能靠生成期把「同一个 cmd 出现在两个地方」变成一条明确的失败。
 *
 * <h2>S3 协议演进门禁（字段号冻结）</h2>
 * {@link #validateBaseline} 把当前 {@code .proto} 的字段与 {@code proto/baseline/field-numbers.txt}
 * 比对：删除已发布字段、改字段名、改类型、复用已发布字段号一律报错；只追加新字段号是唯一合法演进。
 * {@link #validateCmdRegistry} 要求每条 cmd 的第一段在 {@code proto/README.md} 号段表里登记且状态为已用。
 *
 * <p>
 * cmd 大小写敏感：{@code 0_A} 与 {@code 0_a} 是两个不同的键，与
 * {@code ProtobufMappingPool#getMsgClsName} 的判定口径一致。
 */
final class ProtoValidator {

    private ProtoValidator() {
    }

    /**
     * 校验全部协议。
     *
     * @param specs    已解析的协议（无 cmd 标签的 gRPC 文件也在里面，它们不参与重号检查）
     * @param problems 问题收集器
     */
    static void validate(List<ProtoSpec> specs, List<ProtoProblem> problems) {
        for (ProtoSpec spec : specs) {
            validateSingleFile(spec, problems);
        }
        validateAcrossFiles(specs, problems);
    }

    private static void validateSingleFile(ProtoSpec spec, List<ProtoProblem> problems) {
        Map<String, ProtoSpec.Entry> requests = new LinkedHashMap<>();
        Map<String, ProtoSpec.Entry> oneway = new LinkedHashMap<>();
        Map<String, ProtoSpec.Entry> responses = new LinkedHashMap<>();
        Map<String, ProtoSpec.Entry> pushes = new LinkedHashMap<>();
        for (ProtoSpec.Entry entry : spec.entries) {
            switch (entry.kind) {
                case REQUEST:
                    putUnique(requests, entry, spec, "@req", problems);
                    break;
                case REQUEST_ONEWAY:
                    putUnique(oneway, entry, spec, "@req-oneway", problems);
                    break;
                case RESPONSE:
                    putUnique(responses, entry, spec, "@resp", problems);
                    break;
                case PUSH:
                    putUnique(pushes, entry, spec, "@push", problems);
                    break;
                default:
                    break;
            }
        }

        for (ProtoSpec.Entry entry : requests.values()) {
            if (!responses.containsKey(entry.cmd)) {
                problems.add(new ProtoProblem(spec.protoFile.toString(), "message " + entry.message
                        + " 的 @req " + entry.cmd + " 没有对应的 @resp：补一个同 cmd 的下行 message，"
                        + "或把它改成 @req-oneway（明确没有回包）"));
            }
        }
        for (ProtoSpec.Entry entry : responses.values()) {
            if (!requests.containsKey(entry.cmd)) {
                problems.add(new ProtoProblem(spec.protoFile.toString(), "message " + entry.message
                        + " 的 @resp " + entry.cmd + " 没有对应的 @req：纯下行请改成 @push"));
            }
        }
        for (ProtoSpec.Entry entry : oneway.values()) {
            if (responses.containsKey(entry.cmd)) {
                problems.add(new ProtoProblem(spec.protoFile.toString(), "message " + entry.message
                        + " 同时存在 @req-oneway 与 @resp（cmd=" + entry.cmd
                        + "）：有回包就用 @req，没有就删掉 @resp"));
            }
        }
        for (ProtoSpec.Entry entry : pushes.values()) {
            if (requests.containsKey(entry.cmd) || oneway.containsKey(entry.cmd)) {
                problems.add(new ProtoProblem(spec.protoFile.toString(), "message " + entry.message
                        + " 的 @push " + entry.cmd + " 与同文件的上行标签冲突：推送没有对应请求"));
            }
        }
    }

    private static void validateAcrossFiles(List<ProtoSpec> specs, List<ProtoProblem> problems) {
        Map<String, String> requestOwners = new HashMap<>();
        Map<String, String> responseOwners = new HashMap<>();
        Map<String, String> pushOwners = new HashMap<>();
        for (ProtoSpec spec : specs) {
            for (ProtoSpec.Entry entry : spec.entries) {
                String owner = spec.protoFile.getFileName() + "#" + entry.message;
                switch (entry.kind) {
                    case REQUEST:
                    case REQUEST_ONEWAY:
                        register(requestOwners, entry.cmd, owner, "上行", problems);
                        break;
                    case RESPONSE:
                        register(responseOwners, entry.cmd, owner, "下行", problems);
                        break;
                    case PUSH:
                        register(pushOwners, entry.cmd, owner, "推送", problems);
                        register(responseOwners, entry.cmd, owner, "下行", problems);
                        break;
                    default:
                        break;
                }
            }
        }
        for (Map.Entry<String, String> push : pushOwners.entrySet()) {
            String requestOwner = requestOwners.get(push.getKey());
            if (requestOwner != null) {
                problems.add(new ProtoProblem("game-platform/proto", "cmd " + push.getKey()
                        + " 既是 " + requestOwner + " 的上行，又被 " + push.getValue()
                        + " 声明为推送：同一个 cmd 不能同时有请求与推送"));
            }
        }
    }

    private static void register(Map<String, String> owners, String cmd, String owner, String direction,
                                 List<ProtoProblem> problems) {
        String existing = owners.putIfAbsent(cmd, owner);
        if (existing != null && !existing.equals(owner)) {
            problems.add(new ProtoProblem("game-platform/proto", direction + " cmd " + cmd + " 重复声明："
                    + existing + " 与 " + owner + "（运行期后加载的那份会静默覆盖，必须改成不同 cmd）"));
        }
    }

    private static void putUnique(Map<String, ProtoSpec.Entry> target, ProtoSpec.Entry entry, ProtoSpec spec,
                                  String tag, List<ProtoProblem> problems) {
        ProtoSpec.Entry existing = target.putIfAbsent(entry.cmd, entry);
        if (existing != null) {
            problems.add(new ProtoProblem(spec.protoFile.toString(), "cmd " + entry.cmd + " 在本文件里出现了两次 "
                    + tag + "（" + existing.message + " 与 " + entry.message + "）"));
        }
    }

    // ------------------------------------------------------------------ S3：字段号基线

    /** 基线文件里的一行/当前协议里的一个字段。 */
    record BaselineRow(String file, String message, String name, int number, String type) {

        String key() {
            return file + "|" + message + "|" + number;
        }
    }

    /** 基线文本的文件头（生成与刷新都由 {@link #renderBaseline} 写出，避免手改）。 */
    static final String BASELINE_HEADER = """
            # 协议字段号基线（S3 门禁）—— 由 `node scripts/gen-proto-baseline.mjs` 生成，勿手改。
            # 格式：文件路径 | message 名 | 字段名 | 字段号 | 类型（路径相对 proto/，/ 分隔）
            # 规则：删除字段、改字段名、改号、改类型、复用已发布字段号一律被 --check / 网页校验拒绝；
            #       只追加新字段号是唯一合法演进；刷新基线仅在阶段三经审批后执行（见 proto/README.md）。
            """;

    /**
     * 生成基线文本：按文件、message、字段号排序，一行一个字段。
     *
     * @param specs     已解析的协议
     * @param protoRoot 协议根（基线里的文件路径相对它）
     */
    static String renderBaseline(List<ProtoSpec> specs, Path protoRoot) {
        Path root = protoRoot.toAbsolutePath().normalize();
        List<BaselineRow> rows = new ArrayList<>();
        for (ProtoSpec spec : specs) {
            String file = relativeFile(root, spec.protoFile);
            for (ProtoSpec.Field field : spec.fields) {
                rows.add(new BaselineRow(file, field.message(), field.name(), field.number(), field.type()));
            }
        }
        rows.sort(Comparator.comparing(BaselineRow::file)
                .thenComparing(BaselineRow::message)
                .thenComparingInt(BaselineRow::number));
        StringBuilder out = new StringBuilder(BASELINE_HEADER);
        for (BaselineRow row : rows) {
            out.append(row.file()).append(" | ").append(row.message()).append(" | ")
                    .append(row.name()).append(" | ").append(row.number()).append(" | ")
                    .append(row.type()).append('\n');
        }
        return out.toString();
    }

    /**
     * 字段号基线校验：基线里的每个已发布字段必须仍然存在、名称与类型不变；新字段一律通过。
     *
     * @param specs        已解析的协议
     * @param protoRoot    协议根
     * @param baselineFile 基线文件路径（{@code proto/baseline/field-numbers.txt}）
     * @param problems     问题收集器
     */
    static void validateBaseline(List<ProtoSpec> specs, Path protoRoot, Path baselineFile,
                                 List<ProtoProblem> problems) {
        if (!Files.isRegularFile(baselineFile)) {
            problems.add(new ProtoProblem(baselineFile.toString(),
                    "缺少字段号基线：用 `node scripts/gen-proto-baseline.mjs` 生成（已发布字段号冻结，不能没有基线）"));
            return;
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(baselineFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            problems.add(new ProtoProblem(baselineFile.toString(), "读不了字段号基线: " + e.getMessage()));
            return;
        }
        Map<String, BaselineRow> baseline = new LinkedHashMap<>();
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            BaselineRow row = parseBaselineRow(line, baselineFile, problems);
            if (row == null) {
                continue;
            }
            if (baseline.putIfAbsent(row.key(), row) != null) {
                problems.add(new ProtoProblem(baselineFile.toString(),
                        "基线里重复出现同一字段号：" + row.file() + " " + row.message() + " #" + row.number()));
            }
        }

        Path root = protoRoot.toAbsolutePath().normalize();
        Map<String, BaselineRow> current = new LinkedHashMap<>();
        for (ProtoSpec spec : specs) {
            String file = relativeFile(root, spec.protoFile);
            for (ProtoSpec.Field field : spec.fields) {
                BaselineRow row = new BaselineRow(file, field.message(), field.name(), field.number(), field.type());
                current.put(row.key(), row);
            }
        }

        for (BaselineRow published : baseline.values()) {
            BaselineRow now = current.get(published.key());
            String where = published.file() + " " + published.message() + "." + published.name()
                    + " #" + published.number();
            if (now == null) {
                problems.add(new ProtoProblem(where,
                        "已发布字段号不得删除：基线里有 " + published.name() + "（" + published.type() + "）"));
                continue;
            }
            if (!now.name().equals(published.name())) {
                problems.add(new ProtoProblem(where,
                        "已发布字段号不得改名或复用：基线是 " + published.name() + "（" + published.type()
                                + "），当前是 " + now.name() + "（" + now.type() + "）"));
                continue;
            }
            if (!now.type().equals(published.type())) {
                problems.add(new ProtoProblem(where,
                        "已发布字段号不得改类型：基线是 " + published.type() + "，当前是 " + now.type()));
            }
        }
    }

    private static BaselineRow parseBaselineRow(String line, Path baselineFile, List<ProtoProblem> problems) {
        String[] parts = line.split("\\|", -1);
        if (parts.length != 5) {
            problems.add(new ProtoProblem(baselineFile.toString(),
                    "基线行格式非法（应为 文件 | message | 字段 | 号 | 类型）：" + line));
            return null;
        }
        for (int i = 0; i < parts.length; i++) {
            parts[i] = parts[i].trim();
        }
        int number;
        try {
            number = Integer.parseInt(parts[3]);
        } catch (NumberFormatException e) {
            problems.add(new ProtoProblem(baselineFile.toString(), "基线行的字段号不是整数：" + line));
            return null;
        }
        if (parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty() || parts[4].isEmpty() || number <= 0) {
            problems.add(new ProtoProblem(baselineFile.toString(), "基线行缺少必填列：" + line));
            return null;
        }
        return new BaselineRow(parts[0], parts[1], parts[2], number, parts[4]);
    }

    private static String relativeFile(Path protoRoot, Path protoFile) {
        Path file = protoFile.toAbsolutePath().normalize();
        return (file.startsWith(protoRoot) ? protoRoot.relativize(file) : file).toString().replace('\\', '/');
    }

    // ------------------------------------------------------------------ S3：cmd 号段表登记

    /**
     * cmd 号段表登记校验：每条 cmd 的第一段必须出现在 {@code proto/README.md} 的号段表里，且状态为「已用」。
     *
     * @param specs      已解析的协议
     * @param readmeFile 协议目录的 README（号段表出处）
     * @param problems   问题收集器
     */
    static void validateCmdRegistry(List<ProtoSpec> specs, Path readmeFile, List<ProtoProblem> problems) {
        if (!Files.isRegularFile(readmeFile)) {
            problems.add(new ProtoProblem(readmeFile.toString(), "读不到号段表文件（cmd 第一段登记表在 proto/README.md）"));
            return;
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(readmeFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            problems.add(new ProtoProblem(readmeFile.toString(), "读不了号段表文件: " + e.getMessage()));
            return;
        }
        Map<String, String> segments = new LinkedHashMap<>();
        for (String raw : lines) {
            String line = raw.trim();
            if (!line.startsWith("|")) {
                continue;
            }
            String[] parts = line.split("\\|", -1);
            if (parts.length < 5) {
                continue;
            }
            String first = parts[1].trim();
            if (!first.startsWith("`") || !first.endsWith("_*`")) {
                continue;
            }
            String token = first.substring(1, first.length() - 1);
            String prefix = token.substring(0, token.length() - 1);
            if (!prefix.matches("[0-9]+(?:_[0-9]+)*_")) {
                continue;
            }
            segments.put(prefix, parts[3].trim());
        }
        if (segments.isEmpty()) {
            problems.add(new ProtoProblem(readmeFile.toString(),
                    "没有可解析的 cmd 号段表（需要「| `X_*` | 归属 | 状态 |」三列，第一列为 `数字_*`）"));
            return;
        }
        for (ProtoSpec spec : specs) {
            for (ProtoSpec.Entry entry : spec.entries) {
                String matched = null;
                for (String prefix : segments.keySet()) {
                    if (entry.cmd.startsWith(prefix) && (matched == null || prefix.length() > matched.length())) {
                        matched = prefix;
                    }
                }
                String where = entry.message + " 的 cmd " + entry.cmd;
                if (matched == null) {
                    problems.add(new ProtoProblem(spec.protoFile.toString(),
                            where + " 的第一段未在 proto/README.md 号段表登记：新增业务段前先更新号段表"));
                    continue;
                }
                String status = segments.get(matched);
                if (!status.contains("已用")) {
                    problems.add(new ProtoProblem(spec.protoFile.toString(),
                            where + " 使用号段 `" + matched + "*`，但 README 号段表状态是「" + status
                                    + "」：未标记「已用」的号段不允许新增 cmd"));
                }
            }
        }
    }
}
