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
 * {@link UserItemGrantContract#grant} 的手写二进制编解码（线格式就是这段代码）。
 *
 * <h2>线格式</h2>
 * <pre>
 * 请求 v1： [byte version=1][str commandId][long userId][str reason][str operator]
 *           [int itemCount][每项: str type][int defineId][long amount]
 * 请求 v2： v1 的全部字段后 [byte hasConfirmation]；为 1 时继续：
 *           [str deliveryPath][str cacheInstanceId][long cacheRevision]
 *           [str definitionDigest][byte checkFreshness]
 * 应答：   [byte version=2][str commandId][str outcome][str resultCode][str message][long revision]
 *          其中 revision = 在线库存成功后的所有者缓存修订号（离线/拒绝/未执行为 0）
 * </pre>
 * 应答线格式已统一升级：不保留旧版本兼容，GM 与游戏服需同批上线新版本。
 * 其中 {@code str} = {@code [int 字节数][UTF-8 字节]}。
 *
 * <h2>请求里为什么没有「数量」以外的校验位</h2>
 * 校验放在服务端实现里做，线格式只保证「能安全解码」。原因是校验规则会变
 * （上限、定义版本、权限），把它们写进线格式就得跟着改协议版本；
 * 而线格式只该管「字节怎么排」。
 *
 * <h2>解码必须先校验长度与项数</h2>
 * 长度前缀是攻击面：不校验就 {@code new byte[len]}，一个伪造的 {@code 0x7fffffff}
 * 就能让对端分配 2GB。项数同理，先与 {@link ItemGrantRequest#MAX_ITEMS} 比较再逐项读。
 *
 * <p><b>并发</b>：无状态，可共享。
 */
public final class ItemGrantCodec implements PeerMethodCodec {

    /** 不带确认上下文的请求版本。 */
    public static final byte VERSION = 1;

    /** 带确认上下文的请求版本，也是当前唯一的应答版本。 */
    public static final byte VERSION_WITH_CONFIRMATION = 2;

    /** 当前应答版本：带所有者库存修订号。 */
    public static final byte REPLY_VERSION = VERSION_WITH_CONFIRMATION;

    private static final int MAX_PATH_BYTES = 16;

    private static final int MAX_INSTANCE_BYTES = 64;

    private static final int MAX_DEFINITION_DIGEST_BYTES = 64;

    /** 种类名的 UTF-8 字节上限（{@code currency} / {@code prop} 都只有个位数）。 */
    private static final int MAX_TYPE_BYTES = 16;

    /** {@code outcome} 的 UTF-8 字节上限（{@code COMMITTED} 是 9 字节）。 */
    private static final int MAX_OUTCOME_BYTES = 16;

    /** {@code resultCode} 的 UTF-8 字节上限（{@code DEFINE_NOT_EXIST} 是 16 字节）。 */
    private static final int MAX_RESULT_CODE_BYTES = 32;

    /** {@code message} 的 UTF-8 字节上限；超了就截断而不是抛（拒绝原因不该让应答编不出来）。 */
    private static final int MAX_MESSAGE_BYTES = 512;

    @Override
    public byte[] encodeRequest(Object[] arguments) {
        if (arguments == null || arguments.length != 1 || !(arguments[0] instanceof ItemGrantRequest request)) {
            throw new IllegalArgumentException("grant 只接受一个 ItemGrantRequest 参数，实际："
                    + (arguments == null ? "null" : arguments.length + " 个参数"));
        }
        if (request.items() == null || request.items().isEmpty()) {
            throw new IllegalArgumentException("grant 请求至少要有一项物品（空命令只会白走一趟校验）");
        }
        if (request.items().size() > ItemGrantRequest.MAX_ITEMS) {
            throw new IllegalArgumentException("grant 请求的项数 " + request.items().size()
                    + " 超过上限 " + ItemGrantRequest.MAX_ITEMS);
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(64 + request.items().size() * 24);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(request.confirmation() == null ? VERSION : VERSION_WITH_CONFIRMATION);
            writeString(out, request.commandId(), ItemGrantRequest.MAX_COMMAND_ID_BYTES, "commandId");
            out.writeLong(request.userId());
            writeString(out, request.reason(), ItemGrantRequest.MAX_REASON_BYTES, "reason");
            writeString(out, request.operator(), ItemGrantRequest.MAX_OPERATOR_BYTES, "operator");
            out.writeInt(request.items().size());
            for (ItemGrantRequest.Row row : request.items()) {
                writeString(out, row.type(), MAX_TYPE_BYTES, "type");
                out.writeInt(row.defineId());
                out.writeLong(row.amount());
            }
            if (request.confirmation() != null) {
                ItemGrantConfirmation confirmation = request.confirmation();
                out.writeByte(1);
                writeString(out, confirmation.deliveryPath(), MAX_PATH_BYTES, "deliveryPath");
                writeString(out, confirmation.cacheInstanceId(), MAX_INSTANCE_BYTES, "cacheInstanceId");
                out.writeLong(confirmation.cacheRevision());
                writeString(out, confirmation.definitionDigest(), MAX_DEFINITION_DIGEST_BYTES,
                        "definitionDigest");
                out.writeByte(confirmation.checkFreshness() ? 1 : 0);
            }
        } catch (IOException e) {
            throw new IllegalStateException("编码 grant 请求失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object[] decodeRequest(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("grant 请求载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            int version = in.readUnsignedByte();
            if (version != VERSION && version != VERSION_WITH_CONFIRMATION) {
                throw new IllegalArgumentException("grant 请求版本不支持：" + version + "（本端接受 "
                        + VERSION + "/" + VERSION_WITH_CONFIRMATION + "）");
            }
            String commandId = readString(in, ItemGrantRequest.MAX_COMMAND_ID_BYTES, "commandId");
            long userId = in.readLong();
            String reason = readString(in, ItemGrantRequest.MAX_REASON_BYTES, "reason");
            String operator = readString(in, ItemGrantRequest.MAX_OPERATOR_BYTES, "operator");
            int itemCount = in.readInt();
            if (itemCount <= 0 || itemCount > ItemGrantRequest.MAX_ITEMS) {
                throw new IllegalArgumentException("grant 项数非法：" + itemCount + "（上限 "
                        + ItemGrantRequest.MAX_ITEMS + "）；不校验就会让对端按伪造数量分配内存");
            }
            List<ItemGrantRequest.Row> items = new ArrayList<>(Math.min(itemCount, 16));
            for (int i = 0; i < itemCount; i++) {
                String type = readString(in, MAX_TYPE_BYTES, "type");
                int defineId = in.readInt();
                long amount = in.readLong();
                items.add(new ItemGrantRequest.Row(type, defineId, amount));
            }
            ItemGrantConfirmation confirmation = null;
            if (version == VERSION_WITH_CONFIRMATION) {
                int hasConfirmation = in.readUnsignedByte();
                if (hasConfirmation != 1) {
                    throw new IllegalArgumentException("grant v2 必须携带确认上下文标记 1，实际："
                            + hasConfirmation);
                }
                String deliveryPath = readString(in, MAX_PATH_BYTES, "deliveryPath");
                String cacheInstanceId = readString(in, MAX_INSTANCE_BYTES, "cacheInstanceId");
                long cacheRevision = in.readLong();
                String definitionDigest = readString(in, MAX_DEFINITION_DIGEST_BYTES,
                        "definitionDigest");
                int freshness = in.readUnsignedByte();
                if (freshness != 0 && freshness != 1) {
                    throw new IllegalArgumentException("checkFreshness 只能是 0/1：" + freshness);
                }
                confirmation = new ItemGrantConfirmation(deliveryPath, cacheInstanceId, cacheRevision,
                        definitionDigest, freshness == 1);
            }
            requireNoTrailingBytes(in, "请求");
            return new Object[] {new ItemGrantRequest(commandId, userId, reason, operator, items,
                    confirmation)};
        } catch (IOException e) {
            throw new IllegalArgumentException("grant 请求载荷被截断：" + e.getMessage(), e);
        }
    }

    @Override
    public byte[] encodeReply(Object result) {
        if (!(result instanceof ItemGrantReply reply)) {
            throw new IllegalArgumentException("grant 的返回值必须是 ItemGrantReply，实际："
                    + (result == null ? "null" : result.getClass().getName()));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(104);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(REPLY_VERSION);
            writeString(out, reply.commandId(), ItemGrantRequest.MAX_COMMAND_ID_BYTES, "commandId");
            writeString(out, reply.outcome(), MAX_OUTCOME_BYTES, "outcome");
            writeString(out, reply.resultCode(), MAX_RESULT_CODE_BYTES, "resultCode");
            writeString(out, truncate(reply.message(), MAX_MESSAGE_BYTES), MAX_MESSAGE_BYTES, "message");
            out.writeLong(reply.revision());
        } catch (IOException e) {
            throw new IllegalStateException("编码 grant 应答失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object decodeReply(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("grant 应答载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            int version = in.readUnsignedByte();
            if (version != REPLY_VERSION) {
                throw new IllegalArgumentException("grant 应答版本不支持：" + version + "（本端只接受 "
                        + REPLY_VERSION + "）");
            }
            String commandId = readString(in, ItemGrantRequest.MAX_COMMAND_ID_BYTES, "commandId");
            String outcome = readString(in, MAX_OUTCOME_BYTES, "outcome");
            String resultCode = readString(in, MAX_RESULT_CODE_BYTES, "resultCode");
            String message = readString(in, MAX_MESSAGE_BYTES, "message");
            long revision = in.readLong();
            requireNoTrailingBytes(in, "应答");
            return new ItemGrantReply(commandId, outcome, resultCode, message, revision);
        } catch (IOException e) {
            throw new IllegalArgumentException("grant 应答载荷被截断：" + e.getMessage(), e);
        }
    }

    private static void requireVersion(DataInputStream in) throws IOException {
        int version = in.readUnsignedByte();
        if (version != VERSION) {
            throw new IllegalArgumentException("grant 载荷版本不支持：" + version + "（本端是 " + VERSION
                    + "；两端必须同时上线）");
        }
    }

    /**
     * 把消息按 <b>UTF-8 字节</b>截断（不是按 char）。
     *
     * <p>按 char 截断会把一个汉字切成两半，产出非法 UTF-8；对端解码时要么抛，
     * 要么得到一个替换字符 —— 两种都让「拒绝原因」变得不可读，而它恰恰是这条应答里
     * 唯一给人看的东西。所以这里退到最近的字符边界。
     */
    static String truncate(String message, int maxBytes) {
        if (message == null) {
            return "";
        }
        byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return message;
        }
        int end = message.length();
        while (end > 0 && message.substring(0, end).getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            end--;
        }
        return message.substring(0, end);
    }

    private static void writeString(DataOutputStream out, String value, int maxBytes, String field)
            throws IOException {
        String safe = value == null ? "" : value;
        byte[] bytes = safe.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maxBytes) {
            throw new IllegalArgumentException(field + " 的 UTF-8 字节数超上限：" + bytes.length + " > " + maxBytes);
        }
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String readString(DataInputStream in, int maxBytes, String field) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > maxBytes) {
            throw new IllegalArgumentException(field + " 的长度非法：" + length + "（上限 " + maxBytes
                    + "）；不校验就会让对端按一个伪造长度分配内存");
        }
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static void requireNoTrailingBytes(DataInputStream in, String what) throws IOException {
        if (in.available() > 0) {
            throw new IllegalArgumentException("grant " + what + "载荷尾部还有 " + in.available()
                    + " 字节未消费（两端版本不一致？）");
        }
    }
}
