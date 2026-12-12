package com.zyd.game.rpc.useritem;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import com.zyd.game.misc.item.ItemType;
import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * {@link UserItemContract#snapshot} 的手写二进制编解码（线格式就是这段代码）。
 *
 * <h2>线格式（版本 2）</h2>
 * <pre>
 * 请求： [byte version=1][long userId]（请求体未随应答字段变化）
 * 应答： [byte version=2][long userId][long readAtMs][int sourceLen][source UTF-8]
 *        [byte revisionPresent][long revision][int revisionScopeLen][revisionScope UTF-8]
 *        [byte onlinePresent][byte online]
 *        [byte userExistsPresent][byte userExists]
 *        [int rowCount][每行: int typeLen][type UTF-8][int defineId][long amount]
 * </pre>
 * presence = 0 表示 null，后面不带值；= 1 表示有值。编码始终用 v2；解码同时接受 v1，
 * 把 v1 没有的字段还原为 null，因此新 GM 可以读旧游戏服，旧 GM 仍不能读 v2 应答
 * （滚动发布时先升 GM，再升游戏服）。
 *
 * <p><b>种类的写法</b>：用 {@link ItemType#storageName()} 的字符串，而不是枚举序号。
 * 序号会随枚举重排静默改变含义（把货币读成道具），而字符串要么匹配、要么在解码期报错。
 *
 * <p><b>解码必须先校验长度与行数</b>：长度前缀是攻击面 —— 不校验就
 * {@code new byte[len]}，一个伪造的 {@code 0x7fffffff} 就能让对端分配 2GB。
 * 行数同理：{@code rowCount} 先与 {@value ItemSnapshotReply#MAX_ROWS} 比较，再逐行读。
 *
 * <p><b>并发</b>：无状态，可共享。
 */
public final class ItemSnapshotCodec implements PeerMethodCodec {

    /** 兼容旧引用：当前应答版本。 */
    public static final byte VERSION = 2;

    /** 请求体没有变化，仍是版本 1。 */
    public static final byte REQUEST_VERSION = 1;

    /** 应答增加 revision / online / userExists，版本升到 2。 */
    public static final byte REPLY_VERSION = 2;

    /** 旧应答没有扩展字段；仅解码兼容，不再编码。 */
    private static final byte LEGACY_REPLY_VERSION = 1;

    /** {@code source} 的 UTF-8 字节上限。 */
    private static final int MAX_SOURCE_BYTES = 32;

    /** 种类名的 UTF-8 字节上限（{@code currency} / {@code prop} 都只有个位数）。 */
    private static final int MAX_TYPE_BYTES = 16;

    @Override
    public byte[] encodeRequest(Object[] arguments) {
        if (arguments == null || arguments.length != 1 || !(arguments[0] instanceof ItemSnapshotRequest request)) {
            throw new IllegalArgumentException("snapshot 只接受一个 ItemSnapshotRequest 参数，实际："
                    + (arguments == null ? "null" : arguments.length + " 个参数"));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(16);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(REQUEST_VERSION);
            out.writeLong(request.userId());
        } catch (IOException e) {
            throw new IllegalStateException("编码 snapshot 请求失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object[] decodeRequest(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("snapshot 请求载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in, REQUEST_VERSION, "请求");
            long userId = in.readLong();
            requireNoTrailingBytes(in, "请求");
            return new Object[] {new ItemSnapshotRequest(userId)};
        } catch (IOException e) {
            throw new IllegalArgumentException("snapshot 请求载荷被截断：" + e.getMessage(), e);
        }
    }

    @Override
    public byte[] encodeReply(Object result) {
        if (!(result instanceof ItemSnapshotReply reply)) {
            throw new IllegalArgumentException("snapshot 的返回值必须是 ItemSnapshotReply，实际："
                    + (result == null ? "null" : result.getClass().getName()));
        }
        if (reply.rows().size() > ItemSnapshotReply.MAX_ROWS) {
            throw new IllegalArgumentException("快照行数 " + reply.rows().size()
                    + " 超过上限 " + ItemSnapshotReply.MAX_ROWS + "（只能靠增加过滤/分页解决）");
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(64 + reply.rows().size() * 32);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(REPLY_VERSION);
            out.writeLong(reply.userId());
            out.writeLong(reply.readAtMs());
            writeString(out, reply.source(), MAX_SOURCE_BYTES, "source");
            writeNullableLong(out, reply.revision());
            writeString(out, reply.revisionScope(), MAX_SOURCE_BYTES, "revisionScope");
            writeNullableBoolean(out, reply.online());
            writeNullableBoolean(out, reply.userExists());
            out.writeInt(reply.rows().size());
            for (ItemSnapshotReply.Row row : reply.rows()) {
                if (row.type() == null) {
                    throw new IllegalArgumentException("快照行缺 type（defineId=" + row.defineId() + "）");
                }
                writeString(out, row.type().storageName(), MAX_TYPE_BYTES, "type");
                out.writeInt(row.defineId());
                out.writeLong(row.amount());
            }
        } catch (IOException e) {
            throw new IllegalStateException("编码 snapshot 应答失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object decodeReply(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("snapshot 应答载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            int version = in.readUnsignedByte();
            if (version != REPLY_VERSION && version != LEGACY_REPLY_VERSION) {
                throw new IllegalArgumentException("snapshot 应答版本不支持：" + version
                        + "（本端接受 " + LEGACY_REPLY_VERSION + "/" + REPLY_VERSION
                        + "；两端版本不一致？）");
            }
            long userId = in.readLong();
            long readAtMs = in.readLong();
            String source = readString(in, MAX_SOURCE_BYTES, "source");
            Long revision = null;
            String revisionScope = null;
            Boolean online = null;
            Boolean userExists = null;
            if (version >= REPLY_VERSION) {
                revision = readNullableLong(in);
                revisionScope = emptyToNull(
                        readString(in, MAX_SOURCE_BYTES, "revisionScope"));
                online = readNullableBoolean(in, "online");
                userExists = readNullableBoolean(in, "userExists");
            }
            int rowCount = in.readInt();
            if (rowCount < 0 || rowCount > ItemSnapshotReply.MAX_ROWS) {
                throw new IllegalArgumentException("快照行数非法：" + rowCount
                        + "（上限 " + ItemSnapshotReply.MAX_ROWS + "）；不校验就会让对端按伪造数量分配内存");
            }
            List<ItemSnapshotReply.Row> rows = new ArrayList<>(Math.min(rowCount, 64));
            for (int i = 0; i < rowCount; i++) {
                String typeName = readString(in, MAX_TYPE_BYTES, "type");
                int defineId = in.readInt();
                long amount = in.readLong();
                rows.add(new ItemSnapshotReply.Row(parseType(typeName), defineId, amount));
            }
            requireNoTrailingBytes(in, "应答");
            return new ItemSnapshotReply(userId, source, readAtMs, revision, revisionScope,
                    online, userExists, rows);
        } catch (IOException e) {
            throw new IllegalArgumentException("snapshot 应答载荷被截断：" + e.getMessage(), e);
        }
    }

    /**
     * 把线格式里的种类名映射回枚举。
     *
     * <p>未知名字直接报错而不是跳过这一行：跳过会让「对方多了一个新种类」表现为
     * 「这个玩家的某类物品凭空消失」，而两端的版本其实不一致 —— 那种问题查起来极其费时。
     */
    private static ItemType parseType(String typeName) {
        for (ItemType type : ItemType.values()) {
            if (type.storageName().equals(typeName)) {
                return type;
            }
        }
        throw new IllegalArgumentException("未知的物品种类：" + typeName
                + "（两端 ItemType.storageName 不一致？改它需要数据迁移）");
    }

    private static int requireVersion(DataInputStream in, int expected, String what) throws IOException {
        int version = in.readUnsignedByte();
        if (version != expected) {
            throw new IllegalArgumentException("snapshot " + what + "版本不支持：" + version
                    + "（本端期望 " + expected + "；两端必须同时上线）");
        }
        return version;
    }

    private static void writeNullableLong(DataOutputStream out, Long value) throws IOException {
        out.writeByte(value == null ? 0 : 1);
        if (value != null) {
            out.writeLong(value);
        }
    }

    private static Long readNullableLong(DataInputStream in) throws IOException {
        byte present = in.readByte();
        if (present == 0) {
            return null;
        }
        requirePresenceFlag(present, "revision");
        return in.readLong();
    }

    private static void writeNullableBoolean(DataOutputStream out, Boolean value) throws IOException {
        out.writeByte(value == null ? 0 : 1);
        if (value != null) {
            out.writeBoolean(value);
        }
    }

    private static Boolean readNullableBoolean(DataInputStream in, String field) throws IOException {
        byte present = in.readByte();
        if (present == 0) {
            return null;
        }
        requirePresenceFlag(present, field);
        return in.readBoolean();
    }

    private static void requirePresenceFlag(byte flag, String field) {
        if (flag != 1) {
            throw new IllegalArgumentException(field + " 的 presence 标志非法：" + flag
                    + "（只能是 0=null 或 1=有值）");
        }
    }

    private static String emptyToNull(String value) {
        return value.isEmpty() ? null : value;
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
            throw new IllegalArgumentException("snapshot " + what + "载荷尾部还有 " + in.available()
                    + " 字节未消费（两端版本不一致？）");
        }
    }
}
