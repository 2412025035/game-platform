package com.zyd.game.rpc.useritem;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * {@link UserItemExchangeContract#exchange} 的手写二进制编解码（线格式就是这段代码）。
 *
 * <pre>
 * 请求： [byte version=1][str exchangeId][long userId]
 *        [int deductCount][每项: str type][int defineId][long amount]
 *        [int grantCount][每项: str type][int defineId][long amount]
 * 应答： [byte version=1][str exchangeId][str outcome][str deductResult][str grantResult][str message]
 * </pre>
 *
 * <p>{@code str} = {@code [int 字节数][UTF-8 字节]}。长度与项数在分配容器/数组前校验；
 * 业务形态（数量为正、单号字符集、定义是否存在）由游戏服操作层与兑换服务校验。
 * 应答中的空 {@code deductResult} / {@code grantResult} 解码为 {@code null}，表示该步未执行。
 */
public final class ItemExchangeCodec implements PeerMethodCodec {

    /** 线格式版本；改字段必须 +1，且两端同时上线。 */
    public static final byte VERSION = 1;

    private static final int MAX_TYPE_BYTES = 16;

    private static final int MAX_OUTCOME_BYTES = 24;

    private static final int MAX_RESULT_CODE_BYTES = 40;

    private static final int MAX_MESSAGE_BYTES = 512;

    @Override
    public byte[] encodeRequest(Object[] arguments) {
        if (arguments == null || arguments.length != 1
                || !(arguments[0] instanceof ItemExchangeRequest request)) {
            throw new IllegalArgumentException("exchange 只接受一个 ItemExchangeRequest 参数，实际："
                    + (arguments == null ? "null" : arguments.length + " 个参数"));
        }
        requireSide(request.deduct(), "deduct");
        requireSide(request.grant(), "grant");
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(96
                + (request.deduct().size() + request.grant().size()) * 24);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(VERSION);
            writeString(out, request.exchangeId(), ItemExchangeRequest.MAX_EXCHANGE_ID_BYTES,
                    "exchangeId");
            out.writeLong(request.userId());
            writeRows(out, request.deduct(), "deduct");
            writeRows(out, request.grant(), "grant");
        } catch (IOException e) {
            throw new IllegalStateException("编码 exchange 请求失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object[] decodeRequest(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("exchange 请求载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in);
            String exchangeId = readString(in, ItemExchangeRequest.MAX_EXCHANGE_ID_BYTES,
                    "exchangeId");
            long userId = in.readLong();
            List<ItemExchangeRequest.Row> deduct = readRows(in, "deduct");
            List<ItemExchangeRequest.Row> grant = readRows(in, "grant");
            requireNoTrailingBytes(in, "请求");
            return new Object[] {new ItemExchangeRequest(exchangeId, userId, deduct, grant)};
        } catch (IOException e) {
            throw new IllegalArgumentException("exchange 请求载荷被截断：" + e.getMessage(), e);
        }
    }

    @Override
    public byte[] encodeReply(Object result) {
        if (!(result instanceof ItemExchangeReply reply)) {
            throw new IllegalArgumentException("exchange 的返回值必须是 ItemExchangeReply，实际："
                    + (result == null ? "null" : result.getClass().getName()));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(128);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(VERSION);
            writeString(out, reply.exchangeId(), ItemExchangeRequest.MAX_EXCHANGE_ID_BYTES,
                    "exchangeId");
            writeString(out, reply.outcome(), MAX_OUTCOME_BYTES, "outcome");
            writeString(out, reply.deductResult(), MAX_RESULT_CODE_BYTES, "deductResult");
            writeString(out, reply.grantResult(), MAX_RESULT_CODE_BYTES, "grantResult");
            writeString(out, ItemGrantCodec.truncate(reply.message(), MAX_MESSAGE_BYTES),
                    MAX_MESSAGE_BYTES, "message");
        } catch (IOException e) {
            throw new IllegalStateException("编码 exchange 应答失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object decodeReply(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("exchange 应答载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in);
            String exchangeId = readString(in, ItemExchangeRequest.MAX_EXCHANGE_ID_BYTES,
                    "exchangeId");
            String outcome = readString(in, MAX_OUTCOME_BYTES, "outcome");
            String deductResult = emptyToNull(
                    readString(in, MAX_RESULT_CODE_BYTES, "deductResult"));
            String grantResult = emptyToNull(
                    readString(in, MAX_RESULT_CODE_BYTES, "grantResult"));
            String message = readString(in, MAX_MESSAGE_BYTES, "message");
            requireNoTrailingBytes(in, "应答");
            return new ItemExchangeReply(exchangeId, outcome, deductResult, grantResult, message);
        } catch (IOException e) {
            throw new IllegalArgumentException("exchange 应答载荷被截断：" + e.getMessage(), e);
        }
    }

    private static void requireSide(List<ItemExchangeRequest.Row> rows, String side) {
        if (rows == null || rows.isEmpty()) {
            throw new IllegalArgumentException("exchange 的 " + side + " 至少要有一项物品");
        }
        if (rows.size() > ItemExchangeRequest.MAX_ITEMS) {
            throw new IllegalArgumentException("exchange 的 " + side + " 项数 " + rows.size()
                    + " 超过上限 " + ItemExchangeRequest.MAX_ITEMS);
        }
    }

    private static void writeRows(DataOutputStream out, List<ItemExchangeRequest.Row> rows,
                                  String side) throws IOException {
        out.writeInt(rows.size());
        for (ItemExchangeRequest.Row row : rows) {
            if (row == null) {
                throw new IllegalArgumentException("exchange 的 " + side + " 里有 null 项");
            }
            writeString(out, row.type(), MAX_TYPE_BYTES, side + ".type");
            out.writeInt(row.defineId());
            out.writeLong(row.amount());
        }
    }

    private static List<ItemExchangeRequest.Row> readRows(DataInputStream in, String side)
            throws IOException {
        int count = in.readInt();
        if (count <= 0 || count > ItemExchangeRequest.MAX_ITEMS) {
            throw new IllegalArgumentException("exchange " + side + " 项数非法：" + count
                    + "（上限 " + ItemExchangeRequest.MAX_ITEMS
                    + "）；不校验就会让对端按伪造数量分配内存");
        }
        List<ItemExchangeRequest.Row> rows = new ArrayList<>(Math.min(count, 16));
        for (int i = 0; i < count; i++) {
            String type = readString(in, MAX_TYPE_BYTES, side + ".type");
            int defineId = in.readInt();
            long amount = in.readLong();
            rows.add(new ItemExchangeRequest.Row(type, defineId, amount));
        }
        return rows;
    }

    private static void requireVersion(DataInputStream in) throws IOException {
        int version = in.readUnsignedByte();
        if (version != VERSION) {
            throw new IllegalArgumentException("exchange 载荷版本不支持：" + version + "（本端是 "
                    + VERSION + "；两端必须同时上线）");
        }
    }

    private static void writeString(DataOutputStream out, String value, int maxBytes, String field)
            throws IOException {
        String safe = value == null ? "" : value;
        byte[] bytes = safe.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maxBytes) {
            throw new IllegalArgumentException(field + " 的 UTF-8 字节数超上限：" + bytes.length
                    + " > " + maxBytes);
        }
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String readString(DataInputStream in, int maxBytes, String field)
            throws IOException {
        int length = in.readInt();
        if (length < 0 || length > maxBytes) {
            throw new IllegalArgumentException(field + " 的长度非法：" + length + "（上限 "
                    + maxBytes + "）；不校验就会让对端按一个伪造长度分配内存");
        }
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static String emptyToNull(String value) {
        return value.isEmpty() ? null : value;
    }

    private static void requireNoTrailingBytes(DataInputStream in, String what) throws IOException {
        if (in.available() > 0) {
            throw new IllegalArgumentException("exchange " + what + "载荷尾部还有 "
                    + in.available() + " 字节未消费（两端版本不一致？）");
        }
    }
}
