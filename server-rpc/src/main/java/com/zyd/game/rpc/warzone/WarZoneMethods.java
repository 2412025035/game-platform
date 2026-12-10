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

    /** 承载分片的查询服务（2026-12-07）：只读，节点目录 + 承载方案 + 租约。 */
    public static final String PLACEMENT_QUERY_SERVICE_NAME = "zyd.rpc.warzone.v1.PlacementQueryService";

    /** 承载分片的控制服务（2026-12-07）：发布方案、节点注册/续租、刷库上报、手工切主。 */
    public static final String PLACEMENT_CONTROL_SERVICE_NAME = "zyd.rpc.warzone.v1.PlacementControlService";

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

    // ------------------------------------------------------------------ 物理承载分片

    public static final MethodDescriptor<DynamicMessage, DynamicMessage> GET_PLACEMENT =
            RpcMethods.unary(PLACEMENT_QUERY_SERVICE_NAME, "GetPlacementSnapshot",
                    WarZoneProto.getPlacementRequest(), WarZoneProto.getPlacementResponse());

    public static final MethodDescriptor<DynamicMessage, DynamicMessage> GET_NODE_DIRECTORY =
            RpcMethods.unary(PLACEMENT_QUERY_SERVICE_NAME, "GetNodeDirectory",
                    WarZoneProto.nodeDirectoryRequest(), WarZoneProto.nodeDirectoryResponse());

    public static final MethodDescriptor<DynamicMessage, DynamicMessage> LIST_ACTIVE_SHARDS =
            RpcMethods.unary(PLACEMENT_QUERY_SERVICE_NAME, "ListActiveShardsForNode",
                    WarZoneProto.listActiveShardsRequest(), WarZoneProto.listActiveShardsResponse());

    public static final MethodDescriptor<DynamicMessage, DynamicMessage> PUBLISH_PLACEMENT =
            RpcMethods.unary(PLACEMENT_CONTROL_SERVICE_NAME, "PublishPlacement",
                    WarZoneProto.publishPlacementRequest(), WarZoneProto.publishPlacementResponse());

    public static final MethodDescriptor<DynamicMessage, DynamicMessage> REGISTER_NODE =
            RpcMethods.unary(PLACEMENT_CONTROL_SERVICE_NAME, "RegisterOrHeartbeatNode",
                    WarZoneProto.registerNodeRequest(), WarZoneProto.registerNodeResponse());

    public static final MethodDescriptor<DynamicMessage, DynamicMessage> RENEW_LEASES =
            RpcMethods.unary(PLACEMENT_CONTROL_SERVICE_NAME, "RenewShardLeases",
                    WarZoneProto.renewLeasesRequest(), WarZoneProto.renewLeasesResponse());

    public static final MethodDescriptor<DynamicMessage, DynamicMessage> REPORT_FLUSHED =
            RpcMethods.unary(PLACEMENT_CONTROL_SERVICE_NAME, "ReportShardFlushed",
                    WarZoneProto.reportFlushedRequest(), WarZoneProto.reportFlushedResponse());

    public static final MethodDescriptor<DynamicMessage, DynamicMessage> SWITCHOVER_SHARD =
            RpcMethods.unary(PLACEMENT_CONTROL_SERVICE_NAME, "SwitchoverShard",
                    WarZoneProto.switchoverRequest(), WarZoneProto.switchoverResponse());

    /** 交接对账不通过：把这一组退回给交接前的持有者。 */
    public static final MethodDescriptor<DynamicMessage, DynamicMessage> REVERT_SHARD_HANDOFF =
            RpcMethods.unary(PLACEMENT_CONTROL_SERVICE_NAME, "RevertShardHandoff",
                    WarZoneProto.revertHandoffRequest(), WarZoneProto.revertHandoffResponse());

    private WarZoneMethods() {
    }
}