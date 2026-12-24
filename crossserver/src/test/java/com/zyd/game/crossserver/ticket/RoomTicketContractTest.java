package com.zyd.game.crossserver.ticket;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;

/**
 * <b>票据与 linkMode 的契约守卫</b>：
 * <ul>
 *   <li>票据的六个字段号冻结（滚动重启期间新旧版本并存，改号等于改线格式）；</li>
 *   <li>{@code MatchResultNotify.linkMode} 字段预留、房间核心行为不变：
 *       本用例钉住「字段存在、号与类型不变、proto3 标量默认空串」，
 *       路径 A 仍按原样工作，网关实现与灰度规则推迟到后续独立规划。</li>
 * </ul>
 */
public class RoomTicketContractTest {

    private static Path repoRoot() {
        Path root = Path.of("").toAbsolutePath().normalize();
        if (!Files.isDirectory(root.resolve("proto")) && root.getParent() != null) {
            root = root.getParent();
        }
        return root;
    }

    private static FileDescriptorSet descriptorSet(String relativeDs) throws Exception {
        FileDescriptorSet set = FileDescriptorSet.parseFrom(
                Files.readAllBytes(repoRoot().resolve(relativeDs)));
        assertEquals(1, set.getFileCount());
        return set;
    }

    private static DescriptorProto messageOf(FileDescriptorProto file, String name) {
        for (DescriptorProto candidate : file.getMessageTypeList()) {
            if (candidate.getName().equals(name)) {
                return candidate;
            }
        }
        throw new AssertionError("描述符里没有消息 " + name);
    }

    @Test
    public void ticketFieldNumbersAreFrozen() throws Exception {
        FileDescriptorProto file = descriptorSet("proto/com/zyd/game/crossserver/ticket/ds/room_ticket.ds")
                .getFile(0);
        assertEquals("com.zyd.game.crossserver.ticket", file.getPackage());
        DescriptorProto ticket = messageOf(file, "RoomTicket");
        List<String> fields = new ArrayList<>();
        for (FieldDescriptorProto field : ticket.getFieldList()) {
            fields.add(field.getNumber() + ":" + field.getName());
        }
        assertEquals(List.of("1:userId", "2:roomId", "3:leaseEpoch", "4:expireAtMs",
                "5:nonce", "6:ratingDigest"), fields);
    }

    @Test
    public void linkModeIsReservedAsFieldThreeWithoutChangingBehavior() throws Exception {
        DescriptorProto notify = messageOf(
                descriptorSet("proto/com/zyd/game/gameserver/module/room/ds/room.ds").getFile(0),
                "MatchResultNotify");
        FieldDescriptorProto linkMode = notify.getFieldList().stream()
                .filter(field -> "linkMode".equals(field.getName()))
                .findFirst().orElse(null);
        assertTrue("MatchResultNotify 必须保留 linkMode 字段（P4 路径 B 预留）", linkMode != null);
        assertEquals("字段号冻结：客户端已按 3 号读取", 3, linkMode.getNumber());
        assertEquals(FieldDescriptorProto.Type.TYPE_STRING, linkMode.getType());
        assertFalse("proto3 普通标量：未赋值时客户端读空串，路径 A 不启用票据也不受影响",
                linkMode.hasProto3Optional());
    }

    @Test
    public void ticketProtoHasNoCmdTags() throws Exception {
        Path proto = repoRoot().resolve("proto/com/zyd/game/crossserver/ticket/room_ticket.proto");
        String text = Files.readString(proto);
        assertFalse("票据走通道 B，不是客户端 2_*/3_* 帧，不得产生 @req/@resp/@push 标签",
                text.contains("@req") || text.contains("@resp") || text.contains("@push"));
        assertFalse("无 cmd 标签的协议面不生成映射 XML",
                Files.exists(proto.resolveSibling("mapping/room_ticket.xml")));
    }
}
