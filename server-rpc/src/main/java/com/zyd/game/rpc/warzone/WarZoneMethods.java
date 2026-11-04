package com.zyd.game.rpc.warzone;

import com.google.protobuf.DynamicMessage;
import com.zyd.game.rpc.core.RpcMethods;

import io.grpc.MethodDescriptor;

/**
 * 本协议面的方法定义（服务端与客户端共用一份）。
 *
 * <p><b>两个 service，不是一个</b>：查询与发布分开。这样服务端可以<b>只 bind 读服务</b>，
 * 于是「这个进程不提供发布」在运行期是明确的 —— 对端会收到 {@code UNIMPLEMENTED}，
 * 而不是「被业务规则拒绝」。合并成一个 service 之后，没挂写服务的进程连读也提供不了。
 *
 * <p><b>名字必须与 {@code .proto} 一致</b>：对不上就是 {@code UNIMPLEMENTED}（客户端看起来像
 * 「服务端没实现」，实际是名字写错）。{@code WarZoneProtoTest} 会拿描述符核对这几处。
 */
public final class WarZoneMethods {

    /** 与 {@code warzone.proto} 里的 {@code service WarZoneQueryService} 全名一致。 */
    public static final String QUERY_SERVICE_NAME = "zyd.rpc.warzone.v1.WarZoneQueryService";

    /** 与 {@code warzone.proto} 里的 {@code service WarZonePublishService} 全名一致。 */
    public static final String PUBLISH_SERVICE_NAME = "zyd.rpc.warzone.v1.WarZonePublishService";

    public static final MethodDescriptor<DynamicMessage, DynamicMessage> GET_SNAPSHOT =
            RpcMethods.unary(QUERY_SERVICE_NAME, "GetWarZoneSnapshot",
                    WarZoneProto.getSnapshotRequest(), WarZoneProto.getSnapshotResponse());

    public static final MethodDescriptor<DynamicMessage, DynamicMessage> LIST_SNAPSHOTS =
            RpcMethods.unary(QUERY_SERVICE_NAME, "ListWarZoneSnapshots",
                    WarZoneProto.listSnapshotsRequest(), WarZoneProto.listSnapshotsResponse());

    public static final MethodDescriptor<DynamicMessage, DynamicMessage> GET_REVISION =
            RpcMethods.unary(QUERY_SERVICE_NAME, "GetWarZoneRevision",
                    WarZoneProto.revisionRequest(), WarZoneProto.revisionResponse());

    public static final MethodDescriptor<DynamicMessage, DynamicMessage> ROUTE =
            RpcMethods.unary(QUERY_SERVICE_NAME, "WarZoneRoute",
                    WarZoneProto.routeRequest(), WarZoneProto.routeResponse());

    public static final MethodDescriptor<DynamicMessage, DynamicMessage> PUBLISH =
            RpcMethods.unary(PUBLISH_SERVICE_NAME, "PublishWarZone",
                    WarZoneProto.publishRequest(), WarZoneProto.publishResponse());

    private WarZoneMethods() {
    }
}