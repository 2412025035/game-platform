package com.zyd.game.gameserver.user;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
import com.zyd.game.protobuf.support.ProtobufMappingPool;
import com.zyd.game.protobuf.support.ProtobufMappingPool.ProtobufMappingType;

/**
 * <b>线上契约守卫</b>：{@code game-platform/proto/com/zyd/game/gameserver/user/} 与
 * {@link UserCommandListeners} / {@link UserResponses} 必须对得上。
 *
 * <p>登录/用户协议（{@code 0_0 / 0_1 / 0_2 / 0_3 / 0_A / 0_B}）原先只在外部工程的
 * {@code proto_mapping.xml} 与 {@code .ds} 里，2026-12-03 起收进本工程。三份真相
 * （cmd 常量、映射表、描述符集）任何一份漂移都不会编译失败：
 * <ul>
 *   <li>映射表里的 cmd 与 {@code UserResponses.CMD_*} 不一致 → 引擎按 cmd 查不到消息类名，
 *       请求直接 return（客户端表现为「登录没反应」）；</li>
 *   <li>改了 {@code user_messages.proto} 却没重跑 {@code protoc} → 描述符里没有新字段，
 *       运行期抛 {@code 描述符 X 里没有字段 Y}；</li>
 *   <li>消息名对不上 → 反射建消息失败，同样是「没反应」。</li>
 * </ul>
 *
 * <p>找不到协议目录时<b>明确失败</b>（不静默跳过）：跳过等于「协议面被挪走也没人知道」。
 */
public class UserProtoContractTest {

    /** 请求方向必须正好是这四条（多一条或少一条都是漂移）。 */
    private static final List<String> EXPECTED_REQUEST_CMDS = List.of(
            UserResponses.CMD_LOGIN_TEST, UserResponses.CMD_LOGIN,
            UserResponses.CMD_ID_CARD_AUTH, UserResponses.CMD_USER_BEHAVIOR);

    /** 下行方向：四条回包 + 两条踢人通知。 */
    private static final List<String> EXPECTED_RESPONSE_CMDS = List.of(
            UserResponses.CMD_LOGIN_TEST, UserResponses.CMD_LOGIN,
            UserResponses.CMD_ID_CARD_AUTH, UserResponses.CMD_USER_BEHAVIOR,
            UserResponses.NOTIFY_KICK_OUT, UserResponses.NOTIFY_KICK_OUT_4_ADDICTION);

    @Test
    public void mappingCmdsMatchResponseConstants() throws IOException {
        String xml = Files.readString(protoRoot().resolve("mapping").resolve("user.xml"));
        Map<String, String> requests = entries(xml, "req");
        Map<String, String> responses = entries(xml, "resp");

        assertEquals("映射表里的请求 cmd 必须正好是这四条", EXPECTED_REQUEST_CMDS,
                new ArrayList<>(requests.keySet()));
        assertEquals("映射表里的下行 cmd 必须正好是这六条", EXPECTED_RESPONSE_CMDS,
                new ArrayList<>(responses.keySet()));
        assertEquals("LoginRequest", requests.get(UserResponses.CMD_LOGIN));
        assertEquals("LoginResponse", responses.get(UserResponses.CMD_LOGIN));
        assertEquals("TestLoginRequest", requests.get(UserResponses.CMD_LOGIN_TEST));
        assertEquals("TestLoginResponse", responses.get(UserResponses.CMD_LOGIN_TEST));
        assertEquals("idCardAuthReq", requests.get(UserResponses.CMD_ID_CARD_AUTH));
        assertEquals("idCardAuthResp", responses.get(UserResponses.CMD_ID_CARD_AUTH));
        assertEquals("UserBehaviorReq", requests.get(UserResponses.CMD_USER_BEHAVIOR));
        assertEquals("UserBehaviorResp", responses.get(UserResponses.CMD_USER_BEHAVIOR));
        assertEquals("KickOutNotify", responses.get(UserResponses.NOTIFY_KICK_OUT));
        assertEquals("KickOut4AddictionNotify", responses.get(UserResponses.NOTIFY_KICK_OUT_4_ADDICTION));
    }

    /**
     * 两条踢人通知必须被标成<b>推送</b>，而登录回包不是。
     *
     * <p>
     * 这条挡的不是「线上字节」：推送与回包在线上是同一种帧（下行序号恒 0、没有推送标志位），
     * 所以它们必须继续留在 {@code RESPONSE} 表里（上一行断言的就是这个）。它挡的是
     * <b>协议文档与生成规则</b>的漂移：{@code user_messages.proto} 里 {@code 0_A / 0_B}
     * 被写成 {@code @req}（本该是 {@code @push}）时，生成器会要求一个不存在的回包而直接失败；
     * 若有人手工把 XML 里的 {@code kind="push"} 删掉，这条用例会立刻红 ——
     * 否则「哪些下行是服务端主动发起的」就只存在于人的记忆里。
     */
    @Test
    public void pushCmdsAreMarkedInMappingPool() {
        ProtobufMappingPool.instance.loadFiles(
                protoRoot().resolve("mapping").resolve("user.xml").toString());

        assertEquals("com.zyd.game.gameserver.user.KickOutNotify",
                ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.RESPONSE,
                        UserResponses.NOTIFY_KICK_OUT));
        assertTrue("0_A 顶号通知必须是推送",
                ProtobufMappingPool.instance.isPush(UserResponses.NOTIFY_KICK_OUT));
        assertTrue("0_B 防沉迷通知必须是推送",
                ProtobufMappingPool.instance.isPush(UserResponses.NOTIFY_KICK_OUT_4_ADDICTION));
        assertFalse("登录回包不是推送",
                ProtobufMappingPool.instance.isPush(UserResponses.CMD_LOGIN));
    }

    /** 描述符集（{@code .ds}）的包名与文件名必须与映射表一致（映射按 package + '.' + message 拼全名）。 */
    @Test
    public void descriptorSetPackageMatchesMapping() throws IOException {        FileDescriptorSet set = FileDescriptorSet.parseFrom(
                Files.readAllBytes(protoRoot().resolve("ds").resolve("user_messages.ds")));
        assertEquals("一个协议面一个 .ds（多份会互相覆盖描述符池）", 1, set.getFileCount());
        FileDescriptorProto file = set.getFile(0);
        assertEquals("user_messages.proto", file.getName());
        assertEquals("com.zyd.game.gameserver.user", file.getPackage());
    }

    /** 监听器按字段名读请求；拼错字段名的表现是运行期 {@code Key NOT Exist}。 */
    @Test
    public void requestFieldsExistInDescriptor() throws IOException {
        FileDescriptorProto file = descriptor();
        assertHasFields(file, "LoginRequest",
                List.of("sessionId", "zoneId", "reconnect", "clientVersion", "deviceInfo", "os"));
        assertHasFields(file, "TestLoginRequest", List.of("account", "zoneId", "clientVersion"));
        assertHasFields(file, "idCardAuthReq", List.of("name", "idCard"));
        assertHasFields(file, "UserBehaviorReq", List.of("typeId"));
    }

    /** 回包字段名同样按名写入；漏一个字段客户端会恒为 0 而服务端日志一切正常。 */
    @Test
    public void responseFieldsExistInDescriptor() throws IOException {
        FileDescriptorProto file = descriptor();
        assertHasFields(file, "LoginResponse", List.of("resultConst", "resultMsg", "userId", "timestamp",
                "zoneOpenTime", "registerTime", "rqstMsgSeed", "addictionSeconds", "isAdult",
                "latestLoginTime", "latestLogoutTime", "timeOffsetGMT", "zoneId", "zoneName",
                "isAssistAccount", "hadAuthIdCard", "gameId", "accountId", "consecutiveLoginDays"));
        assertHasFields(file, "TestLoginResponse", List.of("resultConst", "resultMsg", "userId"));
        assertHasFields(file, "idCardAuthResp", List.of("resultConst", "isAdult"));
        assertHasFields(file, "UserBehaviorResp", List.of("typeId", "resultConst"));
        assertHasFields(file, "KickOutNotify", List.of("reason"));
        assertHasFields(file, "KickOut4AddictionNotify", List.of("reason"));
    }

    private static FileDescriptorProto descriptor() throws IOException {
        FileDescriptorSet set = FileDescriptorSet.parseFrom(
                Files.readAllBytes(protoRoot().resolve("ds").resolve("user_messages.ds")));
        return set.getFile(0);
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
            assertTrue(message + " 缺字段 " + name + "（监听器/回包会用到它，运行期报 Key NOT Exist）",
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

    /** 从 {@code user.dir} 向上找 {@code game-platform/proto/com/zyd/game/gameserver/user}。 */
    private static Path protoRoot() {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        List<Path> tried = new ArrayList<>();
        Path relative = Path.of("proto", "com", "zyd", "game", "gameserver", "user");
        Path underPlatform = Path.of("game-platform", "proto", "com", "zyd", "game", "gameserver", "user");
        for (int depth = 0; depth < 5 && dir != null; depth++) {
            for (Path candidate : List.of(dir.resolve(relative), dir.resolve(underPlatform))) {
                if (Files.isRegularFile(candidate.resolve("user_messages.proto"))) {
                    return candidate;
                }
                tried.add(candidate);
            }
            dir = dir.getParent();
        }
        throw new AssertionError("找不到 game-platform/proto/com/zyd/game/gameserver/user/user_messages.proto（已试过 "
                + tried + "）；协议面被挪走时必须有人来改这条用例，而不是静默跳过");
    }
}
