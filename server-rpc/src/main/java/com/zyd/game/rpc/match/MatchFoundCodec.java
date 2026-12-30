package com.zyd.game.rpc.match;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * {@link MatchFoundNotice} 的手写二进制编解码（通道 C 负载）。
 *
 * <h2>线格式</h2>
 * <pre>
 * [byte ver=2][str matchId][str roomType][int memberCount]
 * 重复 memberCount 次：[long userId][int zoneId]
 * </pre>
 *
 * <p>v2 删除了 v1 里的链路模式占位字段（恒为 {@code A}）：两端同版本切换，
 * v1 载荷在 v2 端直接按版本不匹配拒绝，不做双版本读取。
 *
 * <p>成员数在分配前先比上限（{@value #MAX_MEMBERS}）：长度/数量前缀是攻击面，
 * 不校验就 {@code new ArrayList<>(count)} 会被一个伪造的大数拖垮。
 *
 * <p><b>并发</b>：无状态，可共享。
 */
public final class MatchFoundCodec {

    public static final byte VERSION = 2;

    /** 一桌最多成员数上限（斗地主 3 人；留出四人 / 扩展余量但拒绝离谱大数）。 */
    public static final int MAX_MEMBERS = 16;

    private static final int MAX_MATCH_ID_BYTES = 64;
    private static final int MAX_ROOM_TYPE_BYTES = 64;

    public byte[] encode(MatchFoundNotice notice) {
        if (notice == null) {
            throw new IllegalArgumentException("匹配结果通知不能为 null");
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(128);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(VERSION);
            writeString(out, notice.matchId(), MAX_MATCH_ID_BYTES, "matchId");
            writeString(out, notice.roomType(), MAX_ROOM_TYPE_BYTES, "roomType");
            List<MatchFoundNotice.Member> members = notice.members();
            if (members.size() > MAX_MEMBERS) {
                throw new IllegalArgumentException("桌成员数超上限：" + members.size() + " > " + MAX_MEMBERS);
            }
            out.writeInt(members.size());
            for (MatchFoundNotice.Member member : members) {
                out.writeLong(member.userId());
                out.writeInt(member.zoneId());
            }
        } catch (IOException e) {
            throw new IllegalStateException("编码匹配结果通知失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    public MatchFoundNotice decode(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("匹配结果通知载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            int version = in.readUnsignedByte();
            if (version != VERSION) {
                throw new IllegalArgumentException("匹配结果通知版本不支持：" + version + "（本端是 " + VERSION + "）");
            }
            String matchId = readString(in, MAX_MATCH_ID_BYTES, "matchId");
            String roomType = readString(in, MAX_ROOM_TYPE_BYTES, "roomType");
            int count = in.readInt();
            if (count < 0 || count > MAX_MEMBERS) {
                throw new IllegalArgumentException("桌成员数非法：" + count + "（上限 " + MAX_MEMBERS + "）");
            }
            List<MatchFoundNotice.Member> members = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                members.add(new MatchFoundNotice.Member(in.readLong(), in.readInt()));
            }
            if (in.available() > 0) {
                throw new IllegalArgumentException("匹配结果通知尾部还有 " + in.available() + " 字节未消费");
            }
            return new MatchFoundNotice(matchId, roomType, members);
        } catch (IOException e) {
            throw new IllegalArgumentException("匹配结果通知载荷被截断：" + e.getMessage(), e);
        }
    }

    private static void writeString(DataOutputStream out, String value, int maxBytes, String field)
            throws IOException {
        byte[] bytes = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maxBytes) {
            throw new IllegalArgumentException(field + " 的 UTF-8 字节数超上限：" + bytes.length + " > " + maxBytes);
        }
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String readString(DataInputStream in, int maxBytes, String field) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > maxBytes) {
            throw new IllegalArgumentException(field + " 的长度非法：" + length + "（上限 " + maxBytes + "）");
        }
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
