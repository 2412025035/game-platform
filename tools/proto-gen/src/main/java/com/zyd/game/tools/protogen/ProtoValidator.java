package com.zyd.game.tools.protogen;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 协议标签的校验：单文件内的成对关系与跨文件的 cmd 重号。
 *
 * <h2>为什么重号必须在生成期挡</h2>
 * 运行期 {@code ProtobufMappingPool} 对同一个 cmd 是「后写覆盖先写」且<b>不报错</b>：
 * 两份协议用了同一个 cmd 时，后加载的那份会静默接管，症状是「某条命令的请求被当成另一条处理」
 * 或者「回包类型对不上、客户端读到空字段」。这类故障在日志里看不出任何异常，
 * 只能靠生成期把「同一个 cmd 出现在两个地方」变成一条明确的失败。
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
}
