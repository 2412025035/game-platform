package com.zyd.game.rpc.account;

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
 * {@code user.listRoles} 的紧凑二进制 v2。
 *
 * <p>请求：账号 id + 区服过滤 + 角色名包含过滤；应答每项额外带可空角色名。
 * v2 故意不兼容 v1：如果新旧进程混跑，旧端必须明确报版本不支持，不能忽略过滤条件后
 * 返回未筛选的角色列表。
 */
public final class UserRolesCodec implements PeerMethodCodec {

    public static final byte VERSION = 2;

    @Override
    public byte[] encodeRequest(Object[] arguments) {
        if (arguments == null || arguments.length != 1 || !(arguments[0] instanceof UserRolesRequest request)) {
            throw new IllegalArgumentException("listRoles 只接受一个 UserRolesRequest");
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(32);
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeByte(VERSION);
            out.writeLong(request.accountId());
            out.writeInt(request.zoneId());
            writeName(out, request.roleName());
        } catch (IOException e) {
            throw new IllegalStateException("编码 listRoles 请求失败", e);
        }
        return bytes.toByteArray();
    }

    @Override
    public Object[] decodeRequest(byte[] payload) {
        try (DataInputStream in = input(payload)) {
            requireVersion(in);
            long accountId = in.readLong();
            int zoneId = in.readInt();
            String roleName = readName(in);
            requireNoTrailing(in, "请求");
            return new Object[] {new UserRolesRequest(accountId, roleName, zoneId)};
        } catch (IOException e) {
            throw new IllegalArgumentException("listRoles 请求载荷非法或被截断", e);
        }
    }

    @Override
    public byte[] encodeReply(Object result) {
        if (!(result instanceof UserRolesReply reply)) {
            throw new IllegalArgumentException("listRoles 返回值必须是 UserRolesReply");
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(32 + reply.roles().size() * 48);
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeByte(VERSION);
            out.writeInt(reply.roles().size());
            for (UserRoleSummary role : reply.roles()) {
                out.writeInt(role.zoneId());
                out.writeLong(role.userId());
                out.writeLong(role.lastLoginTimeMs());
                out.writeByte(role.dataAvailable() ? 1 : 0);
                writeName(out, role.roleName());
            }
        } catch (IOException e) {
            throw new IllegalStateException("编码 listRoles 应答失败", e);
        }
        return bytes.toByteArray();
    }

    @Override
    public Object decodeReply(byte[] payload) {
        try (DataInputStream in = input(payload)) {
            requireVersion(in);
            int count = in.readInt();
            if (count < 0 || count > UserRolesReply.MAX_ROLES) {
                throw new IllegalArgumentException("角色数量非法：" + count);
            }
            List<UserRoleSummary> roles = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                int zoneId = in.readInt();
                long userId = in.readLong();
                long lastLogin = in.readLong();
                int available = in.readUnsignedByte();
                if (available != 0 && available != 1) {
                    throw new IllegalArgumentException("dataAvailable 只能是 0/1：" + available);
                }
                String roleName = readName(in);
                roles.add(new UserRoleSummary(zoneId, userId, lastLogin, available == 1, roleName));
            }
            requireNoTrailing(in, "应答");
            return new UserRolesReply(roles);
        } catch (IOException e) {
            throw new IllegalArgumentException("listRoles 应答载荷非法或被截断", e);
        }
    }

    private static void writeName(DataOutputStream out, String name) throws IOException {
        if (name == null) {
            out.writeInt(-1);
            return;
        }
        byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > UserRolesRequest.MAX_ROLE_NAME_BYTES) {
            throw new IllegalArgumentException("roleName 超过 UTF-8 字节上限：" + bytes.length);
        }
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String readName(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length == -1) {
            return null;
        }
        if (length < 0 || length > UserRolesRequest.MAX_ROLE_NAME_BYTES) {
            throw new IllegalArgumentException("roleName 长度非法：" + length);
        }
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static DataInputStream input(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("listRoles 载荷为空");
        }
        return new DataInputStream(new ByteArrayInputStream(payload));
    }

    private static void requireVersion(DataInputStream in) throws IOException {
        int version = in.readUnsignedByte();
        if (version != VERSION) {
            throw new IllegalArgumentException("listRoles 版本不支持：" + version + "，本端=" + VERSION
                    + "；新旧两端必须同时升级，过滤条件不能被旧端忽略");
        }
    }

    private static void requireNoTrailing(DataInputStream in, String what) throws IOException {
        if (in.available() != 0) {
            throw new IllegalArgumentException("listRoles " + what + "存在尾部字节：" + in.available());
        }
    }
}
