package com.zyd.game.gameserver.module.room;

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
 * <b>房间协议契约守卫</b>：{@code proto/com/zyd/game/gameserver/module/room/} 与
 * {@link RoomCommandListeners} / {@link RoomPushLinks} 必须对得上。
 *
 * <p>三份真相（cmd 常量、映射表、描述符集）任何一份漂移都不会编译失败：
 * <ul>
 *   <li>映射表里的 cmd 与 {@code RoomPushLinks.CMD_*} 不一致 → 引擎按 cmd 查不到消息类名，
 *       请求直接 return（客户端表现为「点了没反应」）；</li>
 *   <li>改了 {@code room.proto} 却没重跑 proto-gen → 描述符里没有新字段，运行期抛
 *       {@code Key NOT Exist}；</li>
 *   <li>推送 cmd 被写成普通 {@code @resp} → 客户端把它当回包配对，主动推送全部丢失。</li>
 * </ul>
 *
 * <p>找不到协议目录时<b>明确失败</b>（不静默跳过）。
 */
public class RoomProtoContractTest {

    /** 上行：七条请求（含匹配入队 / 取消）。 */
    private static final List<String> EXPECTED_REQUEST_CMDS = List.of(
            RoomPushLinks.CMD_CREATE, RoomPushLinks.CMD_JOIN, RoomPushLinks.CMD_LEAVE,
            RoomPushLinks.CMD_READY, RoomPushLinks.CMD_NEXT_ROUND,
            RoomPushLinks.CMD_MATCH, RoomPushLinks.CMD_MATCH_CANCEL);

    /** 下行：七条回包 + 六条推送（顺序即映射文件里的顺序）。 */
    private static final List<String> EXPECTED_RESPONSE_CMDS = List.of(
            RoomPushLinks.CMD_CREATE, RoomPushLinks.CMD_JOIN, RoomPushLinks.CMD_LEAVE,
            RoomPushLinks.CMD_READY, RoomPushLinks.CMD_NEXT_ROUND,
            RoomPushLinks.CMD_MATCH, RoomPushLinks.CMD_MATCH_CANCEL,
            RoomPushLinks.CMD_MATCH_RESULT, RoomPushLinks.CMD_MATCH_ACK,
            RoomPushLinks.CMD_STATE, RoomPushLinks.CMD_SETTLEMENT,
            RoomPushLinks.CMD_DISMISSED, RoomPushLinks.CMD_ERROR);

    @Test
    public void mappingCmdsMatchLinkConstants() throws IOException {
        String xml = Files.readString(protoRoot().resolve("mapping").resolve("room.xml"));
        Map<String, String> requests = entries(xml, "req");
        Map<String, String> responses = entries(xml, "resp");

        assertEquals("映射表里的请求 cmd 必须正好是这七条", EXPECTED_REQUEST_CMDS,
                new ArrayList<>(requests.keySet()));
        assertEquals("映射表里的下行 cmd 必须正好是这十三条", EXPECTED_RESPONSE_CMDS,
                new ArrayList<>(responses.keySet()));
        assertEquals("CreateRoomReq", requests.get(RoomPushLinks.CMD_CREATE));
        assertEquals("JoinRoomReq", requests.get(RoomPushLinks.CMD_JOIN));
        assertEquals("LeaveRoomReq", requests.get(RoomPushLinks.CMD_LEAVE));
        assertEquals("ReadyReq", requests.get(RoomPushLinks.CMD_READY));
        assertEquals("NextRoundReq", requests.get(RoomPushLinks.CMD_NEXT_ROUND));
        assertEquals("MatchReq", requests.get(RoomPushLinks.CMD_MATCH));
        assertEquals("MatchCancelReq", requests.get(RoomPushLinks.CMD_MATCH_CANCEL));
        assertEquals("RoomStateNotify", responses.get(RoomPushLinks.CMD_STATE));
        assertEquals("SettlementNotify", responses.get(RoomPushLinks.CMD_SETTLEMENT));
        assertEquals("RoomDismissedNotify", responses.get(RoomPushLinks.CMD_DISMISSED));
        assertEquals("MatchResultNotify", responses.get(RoomPushLinks.CMD_MATCH_RESULT));
        assertEquals("MatchAckNotify", responses.get(RoomPushLinks.CMD_MATCH_ACK));
        assertEquals("RoomErrorNotify", responses.get(RoomPushLinks.CMD_ERROR));
    }

    /**
     * 四条服务端主动推送必须被标成 push，而五条回包不是。
     *
     * <p>它挡的是「协议文档与生成规则」的漂移：把 {@code @push} 写成 {@code @resp}
     * 时生成器不会失败（两者都进 RESPONSE 表），但客户端与压测端就分不清
     * 「这条下行是回包还是主动推送」了。
     */
    @Test
    public void pushCmdsAreMarkedInMappingPool() {
        ProtobufMappingPool.instance.loadFiles(
                protoRoot().resolve("mapping").resolve("room.xml").toString());

        assertTrue(ProtobufMappingPool.instance.isPush(RoomPushLinks.CMD_STATE));
        assertTrue(ProtobufMappingPool.instance.isPush(RoomPushLinks.CMD_SETTLEMENT));
        assertTrue(ProtobufMappingPool.instance.isPush(RoomPushLinks.CMD_DISMISSED));
        assertTrue(ProtobufMappingPool.instance.isPush(RoomPushLinks.CMD_MATCH_RESULT));
        assertTrue(ProtobufMappingPool.instance.isPush(RoomPushLinks.CMD_MATCH_ACK));
        assertTrue(ProtobufMappingPool.instance.isPush(RoomPushLinks.CMD_ERROR));
        assertFalse("建房回包不是推送", ProtobufMappingPool.instance.isPush(RoomPushLinks.CMD_CREATE));
        assertFalse("加入回包不是推送", ProtobufMappingPool.instance.isPush(RoomPushLinks.CMD_JOIN));
        assertFalse("匹配上行回包不是推送", ProtobufMappingPool.instance.isPush(RoomPushLinks.CMD_MATCH));
        assertEquals("com.zyd.game.gameserver.module.room.RoomStateNotify",
                ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.RESPONSE,
                        RoomPushLinks.CMD_STATE));
    }

    /** 描述符集的包名与文件名必须与映射表一致（映射按 package + '.' + message 拼全名）。 */
    @Test
    public void descriptorSetPackageMatchesMapping() throws IOException {
        FileDescriptorSet set = descriptorSet();
        assertEquals("一个协议面一个 .ds（多份会互相覆盖描述符池）", 1, set.getFileCount());
        FileDescriptorProto file = set.getFile(0);
        assertEquals("room.proto", file.getName());
        assertEquals("com.zyd.game.gameserver.module.room", file.getPackage());
    }

    /** 监听器按字段名读请求；拼错字段名的表现是运行期 {@code Key NOT Exist}。 */
    @Test
    public void requestFieldsExistInDescriptor() throws IOException {
        FileDescriptorProto file = descriptorSet().getFile(0);
        assertHasFields(file, "CreateRoomReq", List.of("roomType"));
        assertHasFields(file, "JoinRoomReq", List.of("roomId"));
        assertHasFields(file, "LeaveRoomReq", List.of("roomId"));
        assertHasFields(file, "ReadyReq", List.of("roomId"));
        assertHasFields(file, "NextRoundReq", List.of("roomId"));
        assertHasFields(file, "MatchReq", List.of("roomType", "rating"));
        assertHasFields(file, "MatchCancelReq", List.of("roomType", "ratingBucket"));
    }

    /** 回包与推送的字段名同样按名读写；漏一个字段客户端会恒为 0 而服务端日志一切正常。 */
    @Test
    public void responseFieldsExistInDescriptor() throws IOException {
        FileDescriptorProto file = descriptorSet().getFile(0);
        assertHasFields(file, "CreateRoomResp", List.of("resultConst", "resultMsg", "roomId", "seat"));
        assertHasFields(file, "JoinRoomResp", List.of("resultConst", "resultMsg"));
        assertHasFields(file, "LeaveRoomResp", List.of("resultConst", "resultMsg"));
        assertHasFields(file, "ReadyResp", List.of("resultConst", "resultMsg"));
        assertHasFields(file, "NextRoundResp", List.of("resultConst"));
        assertHasFields(file, "MatchResultNotify",
                List.of("roomId", "roomType", "linkMode", "route", "userIds"));
        assertHasFields(file, "RoomStateNotify", List.of("room", "seats", "gameView"));
        assertHasFields(file, "RoomInfo", List.of("roomId", "roomType", "gameType", "phase", "round",
                "stateVersion", "deadlineMs", "maxSeats"));
        assertHasFields(file, "SeatView", List.of("index", "userId", "state", "offlineSinceMs"));
        assertHasFields(file, "SettlementNotify", List.of("roomId", "round", "scoreDeltas", "winnerSeat",
                "summary"));
        assertHasFields(file, "RoomDismissedNotify", List.of("roomId", "reason"));
        assertHasFields(file, "RoomErrorNotify", List.of("resultConst", "resultMsg"));
    }

    private static FileDescriptorSet descriptorSet() throws IOException {
        return FileDescriptorSet.parseFrom(Files.readAllBytes(protoRoot().resolve("ds").resolve("room.ds")));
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

    /** 从 {@code user.dir} 向上找 {@code proto/com/zyd/game/gameserver/module/room}。 */
    private static Path protoRoot() {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        List<Path> tried = new ArrayList<>();
        Path relative = Path.of("proto", "com", "zyd", "game", "gameserver", "module", "room");
        Path underPlatform = Path.of("game-platform").resolve(relative);
        for (int depth = 0; depth < 5 && dir != null; depth++) {
            for (Path candidate : List.of(dir.resolve(relative), dir.resolve(underPlatform))) {
                if (Files.isRegularFile(candidate.resolve("room.proto"))) {
                    return candidate;
                }
                tried.add(candidate);
            }
            dir = dir.getParent();
        }
        throw new AssertionError("找不到 proto/com/zyd/game/gameserver/module/room/room.proto（已试过 "
                + tried + "）；协议面被挪走时必须有人来改这条用例，而不是静默跳过");
    }
}
