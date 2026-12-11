package com.zyd.game.gameserver.user.mail;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Test;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;

/**
 * <b>线上契约守卫</b>：{@code game-platform/proto/com/zyd/game/gameserver/user/mail/} 与
 * {@link MailListeners} 必须对得上。
 *
 * <h2>它挡的是哪一类故障</h2>
 * 「cmd 常量、映射表、描述符集」是<b>三份独立的真相</b>，任何一份漂移都不会编译失败：
 * <ul>
 *   <li>映射表里的 cmd 与 {@code MailListeners.CMD_*} 不一致 →
 *       引擎按 cmd 查不到消息类名，<b>直接 return</b>（连回包都没有），
 *       客户端表现为「点领取没反应」，服务端只有一条 {@code NOT EXIST cmd2Msg mapping} WARN；</li>
 *   <li>改了 {@code mail.proto} 却没重跑 {@code protoc} → 描述符里没有新字段，
 *       运行期抛 {@code 描述符 X 里没有字段 Y}（{@code game-platform/proto/README.md} 有同样一条）；</li>
 *   <li>消息名对不上 → 反射建消息失败，同样是「没反应」。</li>
 * </ul>
 * 三者都能被这条用例挡住，代价只是读两个文件。
 *
 * <h2>为什么读的是 {@code .ds} 本身</h2>
 * {@code .ds} 是<b>构建产物但必须入库</b>（离线构建不能有 protoc 前置）。所以「proto 改了、
 * .ds 没重生成」只有在<b>比对两者</b>时才暴露 —— 这里断言的就是两者的字段名与字段号完全一致。
 *
 * <p>找不到 {@code game-platform/proto/com/zyd/game/gameserver/user/mail} 时<b>明确失败</b>（不静默跳过）：
 * 跳过等于「协议面被挪走了也没人知道」，那正是这条守卫失效的方式。
 */
public class MailProtoContractTest {

    /** 期望的 {@code (消息名 → 字段名:字段号列表)}。改协议必须同时改这里与 {@code mail.proto}。 */
    private static final Map<String, List<String>> EXPECTED = expected();

    private static Map<String, List<String>> expected() {
        Map<String, List<String>> expected = new LinkedHashMap<>();
        expected.put("MailAttachmentEntry", List.of("type:1", "defineId:2", "amount:3"));
        expected.put("MailEntry", List.of("mailId:1", "mailType:2", "title:3", "body:4",
                "attachments:5", "createdAtMs:6", "expireAtMs:7", "read:8", "claimed:9", "claimable:10"));
        expected.put("MailListRequest", List.of("limit:1"));
        expected.put("MailListResponse", List.of("mails:1", "unclaimed:2", "status:3"));
        expected.put("MailReadRequest", List.of("mailIds:1"));
        expected.put("MailReadResponse", List.of("updated:1", "unclaimed:2", "status:3"));
        expected.put("MailClaimRequest", List.of("mailId:1"));
        expected.put("MailClaimResponse", List.of("outcome:1", "granted:2", "status:3"));
        return expected;
    }

    /** 映射表里的 cmd 必须与监听器常量一致，且请求/响应消息名成对。 */
    @Test
    public void mappingCmdsMatchListenerConstants() throws IOException {
        String xml = Files.readString(protoRoot().resolve("mapping").resolve("mail.xml"));
        Map<String, String> requests = entries(xml, "req");
        Map<String, String> responses = entries(xml, "resp");

        assertEquals("映射表里的请求 cmd 必须正好是这三条（多一条或少一条都是漂移）",
                List.of(MailListeners.CMD_LIST, MailListeners.CMD_READ, MailListeners.CMD_CLAIM),
                new ArrayList<>(requests.keySet()));
        assertEquals(List.of(MailListeners.CMD_LIST, MailListeners.CMD_READ, MailListeners.CMD_CLAIM),
                new ArrayList<>(responses.keySet()));
        assertEquals("MailListRequest", requests.get(MailListeners.CMD_LIST));
        assertEquals("MailListResponse", responses.get(MailListeners.CMD_LIST));
        assertEquals("MailReadRequest", requests.get(MailListeners.CMD_READ));
        assertEquals("MailReadResponse", responses.get(MailListeners.CMD_READ));
        assertEquals("MailClaimRequest", requests.get(MailListeners.CMD_CLAIM));
        assertEquals("MailClaimResponse", responses.get(MailListeners.CMD_CLAIM));
    }

    /**
     * 描述符集（{@code .ds}）必须与 {@code mail.proto} 的期望一致：
     * 包名、消息集合、每条消息的字段名与字段号。
     *
     * <p>比对的是<b>描述符里真实存在的东西</b>（就是运行期 {@code DynamicMessage} 用的那一份），
     * 而不是再读一遍 {@code .proto} —— 读 proto 只能证明「文本是我写的」。
     */
    @Test
    public void descriptorSetMatchesExpectedContract() throws IOException {
        FileDescriptorSet set = FileDescriptorSet.parseFrom(
                Files.readAllBytes(protoRoot().resolve("ds").resolve("mail.ds")));
        assertEquals("一个协议面一个 .ds（多份会互相覆盖描述符池）", 1, set.getFileCount());
        FileDescriptorProto file = set.getFile(0);
        assertEquals("mail.proto", file.getName());
        assertEquals("com.zyd.game.gameserver.user.mail", file.getPackage());

        Map<String, List<String>> actual = new LinkedHashMap<>();
        for (DescriptorProto message : file.getMessageTypeList()) {
            List<String> fields = new ArrayList<>();
            for (FieldDescriptorProto field : message.getFieldList()) {
                fields.add(field.getName() + ":" + field.getNumber());
            }
            actual.put(message.getName(), fields);
        }
        assertEquals("消息集合或字段与 mail.proto 不一致 —— 改了 .proto 就要重跑 protoc 生成 .ds"
                + "（命令见 game-platform/proto/README.md）", EXPECTED, actual);
    }

    /** 请求里的每个字段名都要能在描述符里查到（监听器拼错字段名的表现是运行期 {@code Key NOT Exist}）。 */
    @Test
    public void listenerFieldNamesExistInDescriptor() throws IOException {
        FileDescriptorSet set = FileDescriptorSet.parseFrom(
                Files.readAllBytes(protoRoot().resolve("ds").resolve("mail.ds")));
        FileDescriptorProto file = set.getFile(0);
        assertHasFields(file, "MailClaimRequest", List.of("mailId"));
        assertHasFields(file, "MailReadRequest", List.of("mailIds"));
        assertHasFields(file, "MailListRequest", List.of("limit"));
        assertHasFields(file, "MailListResponse", List.of("mails", "unclaimed", "status"));
        assertHasFields(file, "MailReadResponse", List.of("updated", "unclaimed", "status"));
        assertHasFields(file, "MailClaimResponse", List.of("outcome", "granted", "status"));
        assertHasFields(file, "MailEntry", List.of("mailId", "mailType", "title", "body",
                "attachments", "createdAtMs", "expireAtMs", "read", "claimed", "claimable"));
        assertHasFields(file, "MailAttachmentEntry", List.of("type", "defineId", "amount"));
    }

    private static void assertHasFields(FileDescriptorProto file, String message, List<String> expected) {
        DescriptorProto found = null;
        for (DescriptorProto candidate : file.getMessageTypeList()) {
            if (candidate.getName().equals(message)) {
                found = candidate;
                break;
            }
        }
        assertTrue("描述符里没有消息 " + message, found != null);
        List<String> actual = new ArrayList<>();
        for (FieldDescriptorProto field : found.getFieldList()) {
            actual.add(field.getName());
        }
        for (String name : expected) {
            assertTrue(message + " 缺字段 " + name + "（监听器会读它，运行期报 Key NOT Exist）",
                    actual.contains(name));
        }
    }

    /** 从映射表里抽 {@code cmd → message}（顺序即文件里的顺序）。 */
    private static Map<String, String> entries(String xml, String element) {
        Pattern pattern = Pattern.compile("<" + element + "\\s+cmd=\"([^\"]+)\"\\s+message=\"([^\"]+)\"");
        Matcher matcher = pattern.matcher(xml);
        Map<String, String> entries = new LinkedHashMap<>();
        while (matcher.find()) {
            entries.put(matcher.group(1), matcher.group(2));
        }
        return entries;
    }

    /**
     * 定位 {@code game-platform/proto/com/zyd/game/gameserver/user/mail}：从 {@code user.dir} 向上找，
     * 兼容「在模块目录跑」与「在聚合根跑」两种 surefire 工作目录。
     */
    private static Path protoRoot() {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        List<Path> tried = new ArrayList<>();
        Path relative = Path.of("proto", "com", "zyd", "game", "gameserver", "user", "mail");
        Path underPlatform = Path.of("game-platform", "proto", "com", "zyd", "game", "gameserver", "user", "mail");
        for (int depth = 0; depth < 5 && dir != null; depth++) {
            for (Path candidate : List.of(dir.resolve(relative), dir.resolve(underPlatform))) {
                if (Files.isRegularFile(candidate.resolve("mail.proto"))) {
                    return candidate;
                }
                tried.add(candidate);
            }
            dir = dir.getParent();
        }
        throw new AssertionError("找不到 game-platform/proto/com/zyd/game/gameserver/user/mail/mail.proto（已试过 "
                + tried + "）；协议面被挪走时必须有人来改这条用例，而不是静默跳过");
    }
}
