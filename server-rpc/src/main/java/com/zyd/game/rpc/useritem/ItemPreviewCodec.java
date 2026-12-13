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

/** {@code user.item.preview} 的 v1 二进制编解码；所有长度在分配前校验。 */
public final class ItemPreviewCodec implements PeerMethodCodec {

    public static final byte VERSION = 1;

    private static final int MAX_TYPE = 16;
    private static final int MAX_CODE = 32;
    private static final int MAX_MESSAGE = 512;
    private static final int MAX_PATH = 16;
    private static final int MAX_INSTANCE = 64;
    private static final int MAX_DIGEST = 64;
    private static final int MAX_NOTICE = 512;
    private static final int MAX_REASON = 128;

    @Override
    public byte[] encodeRequest(Object[] arguments) {
        if (arguments == null || arguments.length != 1
                || !(arguments[0] instanceof ItemPreviewRequest request)) {
            throw new IllegalArgumentException("preview 只接受一个 ItemPreviewRequest");
        }
        if (request.items() == null || request.items().isEmpty()
                || request.items().size() > ItemPreviewRequest.MAX_ITEMS) {
            throw new IllegalArgumentException("preview 物品项数必须在 1.."
                    + ItemPreviewRequest.MAX_ITEMS + " 之间");
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeByte(VERSION);
            out.writeLong(request.userId());
            writeString(out, request.reason(), 32, "reason");
            out.writeInt(request.items().size());
            for (ItemPreviewRequest.Row row : request.items()) {
                writeString(out, row.type(), MAX_TYPE, "type");
                out.writeInt(row.defineId());
                out.writeLong(row.amount());
            }
        } catch (IOException e) {
            throw new IllegalStateException("内存编码不应失败", e);
        }
        return bytes.toByteArray();
    }

    @Override
    public Object[] decodeRequest(byte[] payload) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(requirePayload(payload)))) {
            requireVersion(in);
            long userId = in.readLong();
            String reason = readString(in, 32, "reason");
            int count = in.readInt();
            if (count <= 0 || count > ItemPreviewRequest.MAX_ITEMS) {
                throw new IllegalArgumentException("preview 项数非法：" + count);
            }
            List<ItemPreviewRequest.Row> rows = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                rows.add(new ItemPreviewRequest.Row(readString(in, MAX_TYPE, "type"),
                        in.readInt(), in.readLong()));
            }
            requireNoTrailing(in);
            return new Object[] {new ItemPreviewRequest(userId, reason, rows)};
        } catch (IOException e) {
            throw new IllegalArgumentException("preview 请求被截断", e);
        }
    }

    @Override
    public byte[] encodeReply(Object result) {
        if (!(result instanceof ItemPreviewReply reply)) {
            throw new IllegalArgumentException("preview 应答类型错误");
        }
        List<ItemPreviewReply.Row> rows = reply.rows() == null ? List.of() : reply.rows();
        if (rows.size() > ItemPreviewRequest.MAX_ITEMS) {
            throw new IllegalArgumentException("preview 结果行数超上限");
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeByte(VERSION);
            writeString(out, reply.outcome(), MAX_CODE, "outcome");
            writeString(out, reply.resultCode(), MAX_CODE, "resultCode");
            writeString(out, truncate(reply.message(), MAX_MESSAGE), MAX_MESSAGE, "message");
            out.writeLong(reply.userId());
            out.writeBoolean(reply.online());
            writeString(out, reply.deliveryPath(), MAX_PATH, "deliveryPath");
            out.writeLong(reply.readAtMs());
            writeString(out, reply.cacheInstanceId(), MAX_INSTANCE, "cacheInstanceId");
            out.writeLong(reply.cacheRevision());
            writeString(out, reply.definitionDigest(), MAX_DIGEST, "definitionDigest");
            out.writeInt(rows.size());
            for (ItemPreviewReply.Row row : rows) {
                writeString(out, row.type(), MAX_TYPE, "type");
                out.writeInt(row.defineId());
                out.writeLong(row.requested());
                out.writeLong(row.currentAmount());
                out.writeLong(row.granted());
                out.writeLong(row.overflow());
                writeString(out, row.policy(), MAX_CODE, "policy");
                out.writeLong(row.mailed());
                writeString(out, row.convertedType(), MAX_TYPE, "convertedType");
                out.writeInt(row.convertedDefineId());
                out.writeLong(row.convertedAmount());
                out.writeLong(row.convertedRemainder());
                out.writeBoolean(row.rejected());
                writeString(out, truncate(row.rejectReason(), MAX_REASON), MAX_REASON, "rejectReason");
            }
            writeString(out, truncate(reply.mailNotice(), MAX_NOTICE), MAX_NOTICE, "mailNotice");
        } catch (IOException e) {
            throw new IllegalStateException("内存编码不应失败", e);
        }
        return bytes.toByteArray();
    }

    @Override
    public Object decodeReply(byte[] payload) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(requirePayload(payload)))) {
            requireVersion(in);
            String outcome = readString(in, MAX_CODE, "outcome");
            String resultCode = readString(in, MAX_CODE, "resultCode");
            String message = readString(in, MAX_MESSAGE, "message");
            long userId = in.readLong();
            boolean online = in.readBoolean();
            String path = readString(in, MAX_PATH, "deliveryPath");
            long readAt = in.readLong();
            String instance = readString(in, MAX_INSTANCE, "cacheInstanceId");
            long revision = in.readLong();
            String digest = readString(in, MAX_DIGEST, "definitionDigest");
            int count = in.readInt();
            if (count < 0 || count > ItemPreviewRequest.MAX_ITEMS) {
                throw new IllegalArgumentException("preview 结果行数非法：" + count);
            }
            List<ItemPreviewReply.Row> rows = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                rows.add(new ItemPreviewReply.Row(readString(in, MAX_TYPE, "type"), in.readInt(),
                        in.readLong(), in.readLong(), in.readLong(), in.readLong(),
                        readString(in, MAX_CODE, "policy"), in.readLong(),
                        readString(in, MAX_TYPE, "convertedType"), in.readInt(), in.readLong(),
                        in.readLong(), in.readBoolean(), readString(in, MAX_REASON, "rejectReason")));
            }
            String mailNotice = readString(in, MAX_NOTICE, "mailNotice");
            requireNoTrailing(in);
            return new ItemPreviewReply(outcome, resultCode, message, userId, online, path, readAt,
                    instance, revision, digest, rows, mailNotice);
        } catch (IOException e) {
            throw new IllegalArgumentException("preview 应答被截断", e);
        }
    }

    private static byte[] requirePayload(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("preview 载荷为空");
        }
        return payload;
    }

    private static void requireVersion(DataInputStream in) throws IOException {
        int version = in.readUnsignedByte();
        if (version != VERSION) {
            throw new IllegalArgumentException("preview 版本不支持：" + version);
        }
    }

    private static void requireNoTrailing(DataInputStream in) throws IOException {
        if (in.available() > 0) {
            throw new IllegalArgumentException("preview 载荷有未消费尾字节");
        }
    }

    private static void writeString(DataOutputStream out, String value, int maxBytes, String field)
            throws IOException {
        byte[] bytes = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maxBytes) {
            throw new IllegalArgumentException(field + " 超过 " + maxBytes + " 字节");
        }
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String readString(DataInputStream in, int maxBytes, String field) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > maxBytes) {
            throw new IllegalArgumentException(field + " 长度非法：" + length);
        }
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static String truncate(String value, int maxBytes) {
        if (value == null) {
            return "";
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return value;
        }
        int end = value.length();
        while (end > 0 && value.substring(0, end).getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            end--;
        }
        return value.substring(0, end);
    }
}
