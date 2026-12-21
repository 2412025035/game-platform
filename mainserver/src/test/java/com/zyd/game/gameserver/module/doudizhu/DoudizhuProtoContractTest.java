package com.zyd.game.gameserver.module.doudizhu;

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
 * <b>斗地主协议契约守卫</b>：{@code proto/.../module/doudizhu/} 与 {@link DoudizhuHandler} /
 * {@link DoudizhuListeners} 必须对得上。
 *
 * <p>三份真相（监听器里的 cmd 字面量、映射表、描述符集）任何一份漂移都不会编译失败：
 * 映射里少了 cmd → 引擎按 cmd 查不到消息类名，请求直接 return（客户端「点了没反应」）；
 * 改了 proto 却没重跑 proto-gen → 运行期 {@code Key NOT Exist}；
 * 推送 cmd 写成普通 {@code @resp} → 客户端把它当回包配对，主动推送全部丢失。
 *
 * <p>找不到协议目录时<b>明确失败</b>（不静默跳过）。
 */
public class DoudizhuProtoContractTest {

    private static final String CMD_BID = "3_0";
    private static final String CMD_PLAY = "3_1";
    private static final String CMD_PASS = "3_2";
    private static final String CMD_HINT = "3_3";
    private static final String CMD_DEAL = "3_100";
    private static final String CMD_TURN = "3_101";
    private static final String CMD_PLAYED = "3_102";
    private static final String CMD_TRUSTEE = "3_103";
    private static final String CMD_ERROR = "3_200";

    @Test
    public void mappingCmdsMatchHandlerConstants() throws IOException {
        String xml = Files.readString(protoRoot().resolve("mapping").resolve("doudizhu.xml"));
        Map<String, String> requests = entries(xml, "req");
        Map<String, String> responses = entries(xml, "resp");

        assertEquals(List.of(CMD_BID, CMD_PLAY, CMD_PASS, CMD_HINT), new ArrayList<>(requests.keySet()));
        assertEquals("BidReq", requests.get(CMD_BID));
        assertEquals("PlayReq", requests.get(CMD_PLAY));
        assertEquals("PassReq", requests.get(CMD_PASS));
        assertEquals("HintReq", requests.get(CMD_HINT));

        assertEquals(List.of(CMD_BID, CMD_PLAY, CMD_PASS, CMD_HINT, CMD_DEAL, CMD_TURN, CMD_PLAYED,
                CMD_TRUSTEE, CMD_ERROR), new ArrayList<>(responses.keySet()));
        assertEquals("BidResp", responses.get(CMD_BID));
        assertEquals("PlayResp", responses.get(CMD_PLAY));
        assertEquals("PassResp", responses.get(CMD_PASS));
        assertEquals("HintResp", responses.get(CMD_HINT));
        assertEquals("DealNotify", responses.get(CMD_DEAL));
        assertEquals("TurnNotify", responses.get(CMD_TURN));
        assertEquals("PlayedNotify", responses.get(CMD_PLAYED));
        assertEquals("TrusteeNotify", responses.get(CMD_TRUSTEE));
        assertEquals("DdzErrorNotify", responses.get(CMD_ERROR));
    }

    /** 五条服务端主动推送必须被标成 push，请求回包不是。 */
    @Test
    public void pushCmdsAreMarkedInMappingPool() {
        ProtobufMappingPool.instance.loadFiles(
                protoRoot().resolve("mapping").resolve("doudizhu.xml").toString());
        for (String cmd : List.of(CMD_DEAL, CMD_TURN, CMD_PLAYED, CMD_TRUSTEE, CMD_ERROR)) {
            assertTrue("推送未标记: " + cmd, ProtobufMappingPool.instance.isPush(cmd));
        }
        for (String cmd : List.of(CMD_BID, CMD_PLAY, CMD_PASS, CMD_HINT)) {
            assertFalse("回包不应标成推送: " + cmd, ProtobufMappingPool.instance.isPush(cmd));
        }
        assertEquals("com.zyd.game.gameserver.module.doudizhu.DdzErrorNotify",
                ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.RESPONSE, CMD_ERROR));
    }

    @Test
    public void descriptorSetPackageMatchesMapping() throws IOException {
        FileDescriptorSet set = descriptorSet();
        assertEquals("一个协议面一个 .ds", 1, set.getFileCount());
        FileDescriptorProto file = set.getFile(0);
        assertEquals("doudizhu.proto", file.getName());
        assertEquals("com.zyd.game.gameserver.module.doudizhu", file.getPackage());
    }

    /** 监听器 / 插件按字段名读写；拼错字段名的表现是运行期 {@code Key NOT Exist}。 */
    @Test
    public void requestAndResponseFieldsExistInDescriptor() throws IOException {
        FileDescriptorProto file = descriptorSet().getFile(0);
        assertHasFields(file, "BidReq", List.of("score"));
        assertHasFields(file, "PlayReq", List.of("cards"));
        assertHasFields(file, "PassReq", List.of());
        assertHasFields(file, "HintReq", List.of());
        assertHasFields(file, "BidResp", List.of("resultConst", "resultMsg"));
        assertHasFields(file, "PlayResp", List.of("resultConst", "resultMsg"));
        assertHasFields(file, "PassResp", List.of("resultConst", "resultMsg"));
        assertHasFields(file, "HintResp", List.of("cards"));
        assertHasFields(file, "DealNotify", List.of("hand", "bottom", "landlordSeat", "seat"));
        assertHasFields(file, "TurnNotify", List.of("seat", "deadlineMs", "stage", "target"));
        assertHasFields(file, "PlayedNotify", List.of("seat", "cards", "pattern", "players", "newTrick"));
        assertHasFields(file, "TrusteeNotify", List.of("seat", "trustee"));
        assertHasFields(file, "DdzErrorNotify", List.of("resultConst", "resultMsg"));
        assertHasFields(file, "DdzView", List.of("seat", "hand", "bottom", "landlordSeat", "stage",
                "turnSeat", "deadlineMs", "players", "table", "myBid"));
        assertHasFields(file, "DdzPlayerView", List.of("seat", "userId", "handCount", "landlord", "acted",
                "trustee"));
        assertHasFields(file, "DdzTablePlay", List.of("seat", "cards", "pattern"));
    }

    private static FileDescriptorSet descriptorSet() throws IOException {
        return FileDescriptorSet.parseFrom(Files.readAllBytes(protoRoot().resolve("ds").resolve("doudizhu.ds")));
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
            assertTrue(message + " 缺字段 " + name + "（运行期报 Key NOT Exist）", actual.contains(name));
        }
    }

    private static Map<String, String> entries(String xml, String element) {
        Pattern pattern = Pattern.compile("<" + element + "\\s+cmd=\"([^\"]+)\"\\s+message=\"([^\"]+)\"");
        Matcher matcher = pattern.matcher(xml);
        Map<String, String> entries = new LinkedHashMap<>();
        while (matcher.find()) {
            entries.put(matcher.group(1), matcher.group(2));
        }
        return entries;
    }

    /** 从 {@code user.dir} 向上找 {@code proto/com/zyd/game/gameserver/module/doudizhu}。 */
    private static Path protoRoot() {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        List<Path> tried = new ArrayList<>();
        Path relative = Path.of("proto", "com", "zyd", "game", "gameserver", "module", "doudizhu");
        Path underPlatform = Path.of("game-platform").resolve(relative);
        for (int depth = 0; depth < 5 && dir != null; depth++) {
            for (Path candidate : List.of(dir.resolve(relative), dir.resolve(underPlatform))) {
                if (Files.isRegularFile(candidate.resolve("doudizhu.proto"))) {
                    return candidate;
                }
                tried.add(candidate);
            }
            dir = dir.getParent();
        }
        throw new AssertionError("找不到 " + relative + "（已试过 " + tried + "）");
    }
}
