package com.zyd.game.rpc.warzone;

import com.google.protobuf.Descriptors;
import com.zyd.game.rpc.core.RpcDescriptors;

/**
 * 协议描述符的<b>唯一入口</b>（查询与发布同一份 .ds）：把 {@code warzone.ds} 读成 FileDescriptor，供编解码与服务定义使用。
 *
 * <p><b>字段按名字取，取不到就抛</b>：{@link #field} 在描述符里找不到字段时直接抛并列出全部字段名 ——
 * 这是「改了 {@code .proto} 但忘了重新生成 {@code .ds}」唯一会立刻报错的地方。返回 null 的症状是
 * 运行期 NPE 或「字段永远是默认值」，两者都不会指出是描述符过期。
 *
 * <p><b>并发</b>：描述符由 protobuf 保证不可变且线程安全，可跨线程共享。
 */
public final class WarZoneProto {

    private static final String RESOURCE = "/rpc/warzone/warzone.ds";
    private static final String FILE_NAME = "warzone.proto";

    private static final Descriptors.FileDescriptor FILE = RpcDescriptors.load(RESOURCE, FILE_NAME);

    private WarZoneProto() {
    }

    public static Descriptors.FileDescriptor file() {
        return FILE;
    }

    public static Descriptors.Descriptor warZone() {
        return message("WarZoneMsg");
    }

    public static Descriptors.Descriptor snapshot() {
        return message("SnapshotMsg");
    }

    public static Descriptors.Descriptor getSnapshotRequest() {
        return message("GetWarZoneSnapshotRequest");
    }

    public static Descriptors.Descriptor getSnapshotResponse() {
        return message("GetWarZoneSnapshotResponse");
    }

    public static Descriptors.Descriptor listSnapshotsRequest() {
        return message("ListWarZoneSnapshotsRequest");
    }

    public static Descriptors.Descriptor listSnapshotsResponse() {
        return message("ListWarZoneSnapshotsResponse");
    }

    public static Descriptors.Descriptor revisionRequest() {
        return message("GetWarZoneRevisionRequest");
    }

    public static Descriptors.Descriptor revisionResponse() {
        return message("GetWarZoneRevisionResponse");
    }

    public static Descriptors.Descriptor routeRequest() {
        return message("WarZoneRouteRequest");
    }

    public static Descriptors.Descriptor routeResponse() {
        return message("WarZoneRouteResponse");
    }

    public static Descriptors.Descriptor publishRequest() {
        return message("PublishWarZoneRequest");
    }

    public static Descriptors.Descriptor publishResponse() {
        return message("PublishWarZoneResponse");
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
                    + "（现有：" + known + "）。是不是改了 .proto 但没重新生成 warzone.ds？");
        }
        return found;
    }

    /** 状态枚举按名字取值（找不到就是描述符与代码不一致）。 */
    public static Descriptors.EnumValueDescriptor status(Descriptors.Descriptor response, String name) {
        Descriptors.EnumDescriptor enumType = field(response, "status").getEnumType();
        Descriptors.EnumValueDescriptor value = enumType.findValueByName(name);
        if (value == null) {
            throw new IllegalStateException("状态枚举 " + enumType.getFullName() + " 里没有 " + name
                    + "（改了 .proto 却没重新生成 warzone.ds？）");
        }
        return value;
    }

    private static Descriptors.Descriptor message(String name) {
        Descriptors.Descriptor descriptor = FILE.findMessageTypeByName(name);
        if (descriptor == null) {
            throw new IllegalStateException("warzone.ds 里没有消息 " + name);
        }
        return descriptor;
    }
}