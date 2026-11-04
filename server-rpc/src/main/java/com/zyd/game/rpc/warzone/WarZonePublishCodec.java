package com.zyd.game.rpc.warzone;

import java.util.ArrayList;
import java.util.List;

import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZone;
import com.zyd.game.misc.warzone.ZoneAssignment;

/**
 * 发布请求的编解码（{@code SnapshotMsg} 的编解码与查询侧共用 {@link WarZoneSnapshotCodec}）。
 *
 * <p><b>为什么 {@code snapshot_version} 固定写 0</b>：版本号由存储侧分配。客户端带一个自编的
 * 版本号过来，会让「两个不同内容自称同一版本」重新变成可能 —— 而那种错误只会在事后核对历史时暴露。
 *
 * <p><b>为什么排除清单不上线</b>：它只用于「预览说明」，发布不需要（被排除的服不在任何战区里）。
 * 带上反而会让「发布的」与「预览的」出现两份可能不一致的排除说明。
 *
 * <p><b>并发</b>：全部静态方法，无状态。
 */
public final class WarZonePublishCodec {

    private WarZonePublishCodec() {
    }

    /**
     * 组装发布请求。
     *
     * @param effectiveFromMs 生效起点（由调用方决定；{@code PartitionPlan} 只描述内容，不描述何时生效）
     * @param effectiveToMs   生效终点（不含）；-1 = 直到下一个版本
     * @param operator        操作来源；空字符串在这里就被拒绝
     */
    public static DynamicMessage toPublishRequest(String purpose, PartitionPlan plan, long effectiveFromMs,
                                                  long effectiveToMs, long expectedRevision, String operator,
                                                  boolean force) {
        if (operator == null || operator.isBlank()) {
            throw new IllegalArgumentException("操作来源不能为空：发布记录要能回答「是谁改的」");
        }
        if (effectiveToMs != -1 && effectiveToMs <= effectiveFromMs) {
            throw new IllegalArgumentException("生效区间必须非空：from=" + effectiveFromMs + " to=" + effectiveToMs
                    + "（生效时间由调用方决定，不从 PartitionPlan 推）");
        }
        Descriptors.Descriptor request = WarZoneProto.publishRequest();
        Descriptors.Descriptor snapshotDescriptor = WarZoneProto.snapshot();
        DynamicMessage.Builder snapshot = DynamicMessage.newBuilder(snapshotDescriptor)
                .setField(WarZoneProto.field(snapshotDescriptor, "purpose"), plan.purpose())
                .setField(WarZoneProto.field(snapshotDescriptor, "period_key"), plan.periodKey())
                .setField(WarZoneProto.field(snapshotDescriptor, "snapshot_version"), 0L)
                .setField(WarZoneProto.field(snapshotDescriptor, "directory_version"), plan.directoryVersion())
                .setField(WarZoneProto.field(snapshotDescriptor, "rule_version"), plan.ruleVersion())
                .setField(WarZoneProto.field(snapshotDescriptor, "effective_from_ms"), effectiveFromMs)
                .setField(WarZoneProto.field(snapshotDescriptor, "effective_to_ms"), effectiveToMs)
                .setField(WarZoneProto.field(snapshotDescriptor, "digest"), plan.digest());
        for (WarZone warZone : plan.toWarZones()) {
            snapshot.addRepeatedField(WarZoneProto.field(snapshotDescriptor, "war_zone"),
                    WarZoneSnapshotCodec.toWarZoneMessage(warZone));
        }
        return DynamicMessage.newBuilder(request)
                .setField(WarZoneProto.field(request, "purpose"), purpose)
                .setField(WarZoneProto.field(request, "snapshot"), snapshot.build())
                .setField(WarZoneProto.field(request, "effective_from_ms"), effectiveFromMs)
                .setField(WarZoneProto.field(request, "effective_to_ms"), effectiveToMs)
                .setField(WarZoneProto.field(request, "expected_revision"), expectedRevision)
                .setField(WarZoneProto.field(request, "operator"), operator)
                .setField(WarZoneProto.field(request, "basis_ms"), plan.basisMs())
                .setField(WarZoneProto.field(request, "force"), force)
                .build();
    }

    /**
     * 把发布请求读成待发布的预览结果（服务端用）。
     *
     * <p>排除清单为空：理由见类注释。{@code basisMs} 从请求里取 —— 服务端<b>不</b>用「当前时间」
     * 重算，否则「提前一天准备」会把刚够开服天数的服错误排除（§8.4）。
     */
    public static PartitionPlan toPlan(DynamicMessage publishRequest) {
        Descriptors.Descriptor request = publishRequest.getDescriptorForType();
        DynamicMessage snapshot = (DynamicMessage) publishRequest.getField(
                WarZoneProto.field(request, "snapshot"));
        Descriptors.Descriptor snapshotDescriptor = snapshot.getDescriptorForType();

        List<ZoneAssignment> groups = new ArrayList<>();
        for (Object raw : (List<?>) snapshot.getField(WarZoneProto.field(snapshotDescriptor, "war_zone"))) {
            WarZone warZone = WarZoneSnapshotCodec.toWarZone((DynamicMessage) raw);
            groups.add(new ZoneAssignment(warZone.ref().groupIndex(), warZone.zoneIds(), warZone.resourceIds()));
        }
        return new PartitionPlan(
                (String) snapshot.getField(WarZoneProto.field(snapshotDescriptor, "purpose")),
                (String) snapshot.getField(WarZoneProto.field(snapshotDescriptor, "period_key")),
                (Long) snapshot.getField(WarZoneProto.field(snapshotDescriptor, "rule_version")),
                (Long) snapshot.getField(WarZoneProto.field(snapshotDescriptor, "directory_version")),
                (Long) publishRequest.getField(WarZoneProto.field(request, "basis_ms")),
                groups,
                List.of(),
                (String) snapshot.getField(WarZoneProto.field(snapshotDescriptor, "digest")));
    }
}
