package com.zyd.game.rpc.peer;

import com.google.protobuf.Descriptors;
import com.zyd.game.rpc.core.RpcDescriptors;

/**
 * 通用互调协议描述符的<b>唯一入口</b>：把 {@code peer.ds} 读成 FileDescriptor。
 *
 * <p><b>字段按名字取，取不到就抛</b>：{@link #field} 找不到字段时直接抛并列出全部字段名 ——
 * 这是「改了 {@code .proto} 但忘了重新生成 {@code .ds}」唯一会立刻报错的地方。返回 null 的症状是
 * 运行期 NPE 或「字段永远是默认值」，两者都不会指出是描述符过期。
 *
 * <p><b>并发</b>：描述符由 protobuf 保证不可变且线程安全，可跨线程共享。
 */
public final class PeerProto {

    private static final String RESOURCE = "/rpc/peer/peer.ds";

    private static final String FILE_NAME = "peer.proto";

    private static final Descriptors.FileDescriptor FILE = RpcDescriptors.load(RESOURCE, FILE_NAME);

    private PeerProto() {
    }

    public static Descriptors.FileDescriptor file() {
        return FILE;
    }

    public static Descriptors.Descriptor callRequest() {
        return message("PeerCallRequest");
    }

    public static Descriptors.Descriptor callReply() {
        return message("PeerCallReply");
    }

    /**
     * 按名字取字段描述符。
     *
     * @throws IllegalStateException 描述符里没有这个字段（{@code .ds} 与代码不一致）
     */
    public static Descriptors.FieldDescriptor field(Descriptors.Descriptor descriptor, String name) {
        Descriptors.FieldDescriptor found = descriptor.findFieldByName(name);
        if (found == null) {
            StringBuilder known = new StringBuilder();
            for (Descriptors.FieldDescriptor candidate : descriptor.getFields()) {
                if (known.length() > 0) {
                    known.append(", ");
                }
                known.append(candidate.getName()).append('=').append(candidate.getNumber());
            }
            throw new IllegalStateException("描述符 " + descriptor.getFullName() + " 里没有字段 " + name
                    + "（是不是改了 .proto 但没重新生成 peer.ds？已知字段：" + known + "）");
        }
        return found;
    }

    /** 按名字取状态枚举值，找不到直接抛 —— 与 {@link #field} 同一理由。 */
    public static Descriptors.EnumValueDescriptor status(Descriptors.Descriptor descriptor, String name) {
        Descriptors.FieldDescriptor statusField = field(descriptor, "status");
        Descriptors.EnumValueDescriptor found = statusField.getEnumType().findValueByName(name);
        if (found == null) {
            throw new IllegalStateException("状态枚举里没有 " + name + "（peer.ds 过期？）");
        }
        return found;
    }

    private static Descriptors.Descriptor message(String name) {
        Descriptors.Descriptor found = FILE.findMessageTypeByName(name);
        if (found == null) {
            throw new IllegalStateException("peer.ds 里没有消息 " + name + "（描述符与代码不一致）");
        }
        return found;
    }
}
