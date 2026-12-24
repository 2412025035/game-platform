package com.zyd.game.rpc.settlement;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * {@link SettlementContract#apply} 的<b>手写二进制编解码</b>（线格式就是这段代码）。
 *
 * <h2>线格式（版本 1）</h2>
 * <pre>
 * 请求： [byte ver=1][str roundId][str roomId][str roomTypeId][long userId][int seat]
 *        [long scoreDelta][int winnerSeat][str summary][raw detail]
 * 应答： [byte ver=1][byte applied][str reason][long scoreAfter]
 * </pre>
 * （{@code str/raw} 都是 int 长度前缀 + 字节，上限见 {@link SettlementWire}）
 *
 * <p><b>每一段都先比上限再分配</b>：长度前缀是攻击面，不校验就 {@code new byte[len]}
 * 会让一个伪造的 {@code 0x7fffffff} 变成 2GB 分配。解码还要求<b>没有剩余字节</b>：
 * 多余字节说明两端版本不一致，静默忽略会让新字段永远读成默认值。
 *
 * <p><b>并发</b>：无状态，可共享。
 */
public final class SettlementApplyCodec implements PeerMethodCodec {

    /** 线格式版本；改字段必须 +1，且两端同时上线。 */
    public static final byte VERSION = 1;

    @Override
    public byte[] encodeRequest(Object[] arguments) {
        if (arguments == null || arguments.length != 1
                || !(arguments[0] instanceof SettlementApplyRequest request)) {
            throw new IllegalArgumentException("apply 只接受一个 SettlementApplyRequest 参数，实际："
                    + (arguments == null ? "null" : arguments.length + " 个参数"));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(256);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(VERSION);
            SettlementWire.writeString(out, request.roundId(), SettlementWire.MAX_ROUND_ID_BYTES, "roundId");
            SettlementWire.writeString(out, request.roomId(), SettlementWire.MAX_ROOM_ID_BYTES, "roomId");
            SettlementWire.writeString(out, request.roomTypeId(), SettlementWire.MAX_ROOM_TYPE_BYTES, "roomTypeId");
            out.writeLong(request.userId());
            out.writeInt(request.seat());
            out.writeLong(request.scoreDelta());
            out.writeInt(request.winnerSeat());
            SettlementWire.writeString(out, request.summary(), SettlementWire.MAX_SUMMARY_BYTES, "summary");
            SettlementWire.writeBytes(out, request.detail(), SettlementWire.MAX_DETAIL_BYTES, "detail");
        } catch (IOException e) {
            throw new IllegalStateException("编码结算请求失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object[] decodeRequest(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("结算请求载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in);
            String roundId = SettlementWire.readString(in, SettlementWire.MAX_ROUND_ID_BYTES, "roundId");
            String roomId = SettlementWire.readString(in, SettlementWire.MAX_ROOM_ID_BYTES, "roomId");
            String roomTypeId = SettlementWire.readString(in, SettlementWire.MAX_ROOM_TYPE_BYTES, "roomTypeId");
            long userId = in.readLong();
            int seat = in.readInt();
            long scoreDelta = in.readLong();
            int winnerSeat = in.readInt();
            String summary = SettlementWire.readString(in, SettlementWire.MAX_SUMMARY_BYTES, "summary");
            byte[] detail = SettlementWire.readBytes(in, SettlementWire.MAX_DETAIL_BYTES, "detail");
            SettlementWire.requireNoTrailingBytes(in);
            return new Object[] {new SettlementApplyRequest(roundId, roomId, roomTypeId, userId, seat,
                    scoreDelta, winnerSeat, summary, detail)};
        } catch (IOException e) {
            throw new IllegalArgumentException("结算请求载荷被截断：" + e.getMessage(), e);
        }
    }

    @Override
    public byte[] encodeReply(Object result) {
        if (!(result instanceof SettlementApplyReply reply)) {
            throw new IllegalArgumentException("apply 的返回值必须是 SettlementApplyReply，实际："
                    + (result == null ? "null" : result.getClass().getName()));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(VERSION);
            out.writeByte(reply.applied() ? 1 : 0);
            SettlementWire.writeString(out, reply.reason(), SettlementWire.MAX_REASON_BYTES, "reason");
            out.writeLong(reply.scoreAfter());
        } catch (IOException e) {
            throw new IllegalStateException("编码结算应答失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object decodeReply(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("结算应答载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in);
            int applied = in.readUnsignedByte();
            if (applied != 0 && applied != 1) {
                throw new IllegalArgumentException("结算应答的 applied 只能是 0/1，实际：" + applied);
            }
            String reason = SettlementWire.readString(in, SettlementWire.MAX_REASON_BYTES, "reason");
            long scoreAfter = in.readLong();
            SettlementWire.requireNoTrailingBytes(in);
            return new SettlementApplyReply(applied == 1, reason, scoreAfter);
        } catch (IOException e) {
            throw new IllegalArgumentException("结算应答载荷被截断：" + e.getMessage(), e);
        }
    }

    private static void requireVersion(DataInputStream in) throws IOException {
        int version = in.readUnsignedByte();
        if (version != VERSION) {
            throw new IllegalArgumentException("结算载荷版本不支持：" + version + "（本端是 " + VERSION
                    + "；两端必须同时上线）");
        }
    }
}
