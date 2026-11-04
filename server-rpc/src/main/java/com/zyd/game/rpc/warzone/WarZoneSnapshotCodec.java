package com.zyd.game.rpc.warzone;

import java.util.ArrayList;
import java.util.List;

import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import com.zyd.game.misc.warzone.WarZone;
import com.zyd.game.misc.warzone.WarZoneRef;
import com.zyd.game.misc.warzone.WarZoneSnapshot;

/**
 * 战区快照 ↔ protobuf 动态消息的<b>唯一编解码</b>。
 *
 * <p><b>为什么只有一处</b>：读面与写面都要转。两处各写一份时，「少填一个字段」不会报错 ——
 * 只会表现为「摘要对不上」或「跨周期查不到」。摘要对不上至少还能被比对抓住；
 * 少填 {@code period_key} 则完全无声。
 *
 * <p><b>摘要原样搬运，不在两端重算</b>：{@code digest} 是内容身份，由发布侧算好。
 * 接收方重算等于引入第二份规范文本实现 —— 一旦排序规则不同，同一份内容会得到两个摘要，
 * 而这正是 M02 里修过一次的缺陷（预览摘要与发布摘要不同口径）。
 *
 * <p><b>并发</b>：全部静态方法，无状态。
 */
public final class WarZoneSnapshotCodec {

    private WarZoneSnapshotCodec() {
    }

    /** {@code SnapshotMsg} → 领域快照。 */
    public static WarZoneSnapshot toSnapshot(DynamicMessage message) {
        Descriptors.Descriptor descriptor = message.getDescriptorForType();
        List<WarZone> warZones = new ArrayList<>();
        for (Object raw : (List<?>) message.getField(WarZoneProto.field(descriptor, "war_zone"))) {
            warZones.add(toWarZone((DynamicMessage) raw));
        }
        return new WarZoneSnapshot(
                (String) message.getField(WarZoneProto.field(descriptor, "purpose")),
                (String) message.getField(WarZoneProto.field(descriptor, "period_key")),
                (Long) message.getField(WarZoneProto.field(descriptor, "snapshot_version")),
                (Long) message.getField(WarZoneProto.field(descriptor, "directory_version")),
                (Long) message.getField(WarZoneProto.field(descriptor, "rule_version")),
                (Long) message.getField(WarZoneProto.field(descriptor, "effective_from_ms")),
                (Long) message.getField(WarZoneProto.field(descriptor, "effective_to_ms")),
                warZones,
                (String) message.getField(WarZoneProto.field(descriptor, "digest")));
    }

    /** {@code WarZoneMsg} → 领域战区。 */
    public static WarZone toWarZone(DynamicMessage message) {
        Descriptors.Descriptor descriptor = message.getDescriptorForType();
        return new WarZone(new WarZoneRef(
                (String) message.getField(WarZoneProto.field(descriptor, "purpose")),
                (String) message.getField(WarZoneProto.field(descriptor, "period_key")),
                (Integer) message.getField(WarZoneProto.field(descriptor, "group_index"))),
                ints(message, descriptor, "zone_id"), ints(message, descriptor, "resource_id"));
    }

    /** 领域快照 → {@code SnapshotMsg}。 */
    public static DynamicMessage toSnapshotMessage(WarZoneSnapshot snapshot) {
        Descriptors.Descriptor descriptor = WarZoneProto.snapshot();
        DynamicMessage.Builder builder = DynamicMessage.newBuilder(descriptor)
                .setField(WarZoneProto.field(descriptor, "purpose"), snapshot.purpose())
                .setField(WarZoneProto.field(descriptor, "period_key"), snapshot.periodKey())
                .setField(WarZoneProto.field(descriptor, "snapshot_version"), snapshot.snapshotVersion())
                .setField(WarZoneProto.field(descriptor, "directory_version"), snapshot.directoryVersion())
                .setField(WarZoneProto.field(descriptor, "rule_version"), snapshot.ruleVersion())
                .setField(WarZoneProto.field(descriptor, "effective_from_ms"), snapshot.effectiveFromMs())
                .setField(WarZoneProto.field(descriptor, "effective_to_ms"), snapshot.effectiveToMs())
                .setField(WarZoneProto.field(descriptor, "digest"), snapshot.digest());
        for (WarZone warZone : snapshot.warZones()) {
            builder.addRepeatedField(WarZoneProto.field(descriptor, "war_zone"), toWarZoneMessage(warZone));
        }
        return builder.build();
    }

    /** 领域战区 → {@code WarZoneMsg}。 */
    public static DynamicMessage toWarZoneMessage(WarZone warZone) {
        Descriptors.Descriptor descriptor = WarZoneProto.warZone();
        DynamicMessage.Builder builder = DynamicMessage.newBuilder(descriptor)
                .setField(WarZoneProto.field(descriptor, "purpose"), warZone.ref().purpose())
                .setField(WarZoneProto.field(descriptor, "period_key"), warZone.ref().periodKey())
                .setField(WarZoneProto.field(descriptor, "group_index"), warZone.ref().groupIndex());
        for (int zoneId : warZone.zoneIds()) {
            builder.addRepeatedField(WarZoneProto.field(descriptor, "zone_id"), zoneId);
        }
        for (int resourceId : warZone.resourceIds()) {
            builder.addRepeatedField(WarZoneProto.field(descriptor, "resource_id"), resourceId);
        }
        return builder.build();
    }

    private static List<Integer> ints(DynamicMessage message, Descriptors.Descriptor descriptor, String name) {
        List<Integer> values = new ArrayList<>();
        for (Object raw : (List<?>) message.getField(WarZoneProto.field(descriptor, name))) {
            values.add((Integer) raw);
        }
        return values;
    }
}