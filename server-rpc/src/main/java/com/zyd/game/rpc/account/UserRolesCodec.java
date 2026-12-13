package com.zyd.game.rpc.account;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/** {@code user.listRoles} 的紧凑二进制 v1：账号 id + 角色数量 + 每项 zone/user/lastLogin/available。 */
public final class UserRolesCodec implements PeerMethodCodec {

    public static final byte VERSION = 1;

    @Override
    public byte[] encodeRequest(Object[] arguments) {
        if (arguments == null || arguments.length != 1 || !(arguments[0] instanceof UserRolesRequest request)) {
            throw new IllegalArgumentException("listRoles 只接受一个 UserRolesRequest");
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(16);
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeByte(VERSION);
            out.writeLong(request.accountId());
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
            requireNoTrailing(in, "请求");
            return new Object[] {new UserRolesRequest(accountId)};
        } catch (IOException e) {
            throw new IllegalArgumentException("listRoles 请求载荷非法或被截断", e);
        }
    }

    @Override
    public byte[] encodeReply(Object result) {
        if (!(result instanceof UserRolesReply reply)) {
            throw new IllegalArgumentException("listRoles 返回值必须是 UserRolesReply");
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(16 + reply.roles().size() * 29);
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeByte(VERSION);
            out.writeInt(reply.roles().size());
            for (UserRoleSummary role : reply.roles()) {
                out.writeInt(role.zoneId());
                out.writeLong(role.userId());
                out.writeLong(role.lastLoginTimeMs());
                out.writeByte(role.dataAvailable() ? 1 : 0);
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
                roles.add(new UserRoleSummary(zoneId, userId, lastLogin, available == 1));
            }
            requireNoTrailing(in, "应答");
            return new UserRolesReply(roles);
        } catch (IOException e) {
            throw new IllegalArgumentException("listRoles 应答载荷非法或被截断", e);
        }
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
            throw new IllegalArgumentException("listRoles 版本不支持：" + version + "，本端=" + VERSION);
        }
    }

    private static void requireNoTrailing(DataInputStream in, String what) throws IOException {
        if (in.available() != 0) {
            throw new IllegalArgumentException("listRoles " + what + "存在尾部字节：" + in.available());
        }
    }
}
