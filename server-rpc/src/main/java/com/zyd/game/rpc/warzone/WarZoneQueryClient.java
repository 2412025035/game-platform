package com.zyd.game.rpc.warzone;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import com.zyd.game.misc.warzone.WarZone;
import com.zyd.game.misc.warzone.WarZoneRef;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.sync.WarZoneSnapshotSource;
import com.zyd.game.rpc.core.RpcChannel;

/**
 * 读面的客户端：游戏服查归属、跨服按固定版本取成员、GM 查当前/未来/历史。
 *
 * <p><b>为什么返回值是「状态 + 内容」而不是抛异常</b>：{@code NOT_PUBLISHED} 与
 * {@code VERSION_NOT_FOUND} 是<b>领域结论</b>（还没发布 / 版本不存在），调用方要按它们做决定
 * （拦住活动、显示「未发布」、拒绝一条错版本的消息）。做成异常后调用方会写成
 * {@code catch (Exception e) { 当作没发布 }} —— 而那会把网络故障也当成「没发布」。
 * 真正的传输故障（UNAVAILABLE / DEADLINE_EXCEEDED）仍然抛
 * {@link io.grpc.StatusRuntimeException}。
 *
 * <p><b>摘要原样带回</b>：{@link SnapshotReply#snapshot()} 的 {@code digest} 是服务端那份，
 * 调用方可以与本地的比对（§8.5「摘要不符报 NOT_READY」）。本类<b>不</b>重算摘要。
 *
 * <p><b>预加载怎么用</b>：{@link #latest} 取「最新但可能还没生效」的版本，
 * {@link #asSource()} 把它接成本地刷新器的来源 —— 游戏服按周期刷新即可，
 * 不必在版本切换那一刻再去取（见 {@code com.zyd.game.misc.warzone.sync}）。
 *
 * <p><b>并发</b>：底层 {@link RpcChannel} 线程安全，本类可被多线程共享；{@code close()} 之后不可再用。
 */
public final class WarZoneQueryClient implements AutoCloseable {

    private final RpcChannel channel;

    private WarZoneQueryClient(RpcChannel channel) {
        this.channel = channel;
    }

    /**
     * @param deadlineMs 单次调用超时；必须为正（不提供「无限等」，见 {@link RpcChannel}）
     */
    public static WarZoneQueryClient connect(String host, int port, long deadlineMs) {
        return new WarZoneQueryClient(RpcChannel.connect(host, port, deadlineMs));
    }

    /** 取 {@code atMs} 时刻生效的版本。 */
    public SnapshotReply snapshotAt(String purpose, long atMs) {
        Descriptors.Descriptor descriptor = WarZoneProto.getSnapshotRequest();
        DynamicMessage request = DynamicMessage.newBuilder(descriptor)
                .setField(WarZoneProto.field(descriptor, "purpose"), purpose)
                .setField(WarZoneProto.field(descriptor, "at_ms"), atMs)
                .build();
        return snapshotReply(channel.call(WarZoneMethods.GET_SNAPSHOT, request));
    }

    /** 取指定版本（跨服/延迟启动的活动钉死版本时用）。 */
    public SnapshotReply snapshotOfVersion(String purpose, long snapshotVersion) {
        Descriptors.Descriptor descriptor = WarZoneProto.getSnapshotRequest();
        DynamicMessage request = DynamicMessage.newBuilder(descriptor)
                .setField(WarZoneProto.field(descriptor, "purpose"), purpose)
                .setField(WarZoneProto.field(descriptor, "snapshot_version"), snapshotVersion)
                .build();
        return snapshotReply(channel.call(WarZoneMethods.GET_SNAPSHOT, request));
    }

    /**
     * 取该用途的<b>最新版本</b>，<b>不管它是否已经生效</b>（节点预加载下一期用）。
     *
     * <p><b>为什么不能用 {@link #snapshotAt} 代替</b>：按时刻查只回答「那一刻生效的是谁」，
     * 未来才生效的版本查不到 —— 拿它做刷新，节点永远比发布晚一个周期（任务书 §8.5）。
     */
    public SnapshotReply latest(String purpose) {
        Descriptors.Descriptor descriptor = WarZoneProto.getSnapshotRequest();
        DynamicMessage request = DynamicMessage.newBuilder(descriptor)
                .setField(WarZoneProto.field(descriptor, "purpose"), purpose)
                .setField(WarZoneProto.field(descriptor, "latest"), true)
                .build();
        return snapshotReply(channel.call(WarZoneMethods.GET_SNAPSHOT, request));
    }

    /**
     * 适配成本地刷新器的来源：{@code new WarZoneSync(client.asSource(), nodeCache)}。
     *
     * <p><b>状态怎么映射</b>：{@code OK} → 有；{@code NOT_PUBLISHED} / {@code VERSION_NOT_FOUND} → 空；
     * <b>传输故障照常抛</b>（{@link io.grpc.StatusRuntimeException}）—— 折成空会让节点把
     * 「连不上」当成「还没发布」并继续用旧数据，而两者的处置完全不同。
     */
    public WarZoneSnapshotSource asSource() {
        return new ClientSource(this);
    }

    /**
     * 区间内发布过的版本（按版本升序）。
     *
     * <p><b>为什么要单独一条方法</b>：{@link #snapshotAt} 只回答「那一刻是哪个版本」，
     * 问不出「这个区间里都发过哪些」—— 而 GM 页面要的是列表。空列表是<b>正常结论</b>
     * （该区间没发布），不是「没发布过任何东西」；后者要用 {@link #latest} 区分。
     */
    public List<WarZoneSnapshot> history(String purpose, long fromMs, long toMs) {
        Descriptors.Descriptor descriptor = WarZoneProto.listSnapshotsRequest();
        DynamicMessage request = DynamicMessage.newBuilder(descriptor)
                .setField(WarZoneProto.field(descriptor, "purpose"), purpose)
                .setField(WarZoneProto.field(descriptor, "from_ms"), fromMs)
                .setField(WarZoneProto.field(descriptor, "to_ms"), toMs)
                .build();
        DynamicMessage response = channel.call(WarZoneMethods.LIST_SNAPSHOTS, request);
        Descriptors.FieldDescriptor snapshotField =
                WarZoneProto.field(response.getDescriptorForType(), "snapshot");
        List<WarZoneSnapshot> snapshots = new ArrayList<>();
        for (Object raw : (List<?>) response.getField(snapshotField)) {
            snapshots.add(WarZoneSnapshotCodec.toSnapshot((DynamicMessage) raw));
        }
        return List.copyOf(snapshots);
    }

    /**
     * 当前修订号（乐观锁令牌；从未发布过返回 0）。
     *
     * <p><b>GM 提人工发布前必须先读它</b>：{@code expectedRevision} 不是可以猜的值 ——
     * 猜 0 会在已有发布时必然冲突，猜大了会静默通过并覆盖掉别人的改动。
     */
    public long currentRevision(String purpose) {
        Descriptors.Descriptor descriptor = WarZoneProto.revisionRequest();
        DynamicMessage request = DynamicMessage.newBuilder(descriptor)
                .setField(WarZoneProto.field(descriptor, "purpose"), purpose)
                .build();
        DynamicMessage response = channel.call(WarZoneMethods.GET_REVISION, request);
        return (Long) response.getField(
                WarZoneProto.field(response.getDescriptorForType(), "revision"));
    }

    /** 反向索引：某个服在 {@code atMs} 属于哪个战区。 */
    public RouteReply route(String purpose, long atMs, int zoneId) {
        Descriptors.Descriptor descriptor = WarZoneProto.routeRequest();
        DynamicMessage request = DynamicMessage.newBuilder(descriptor)
                .setField(WarZoneProto.field(descriptor, "purpose"), purpose)
                .setField(WarZoneProto.field(descriptor, "at_ms"), atMs)
                .setField(WarZoneProto.field(descriptor, "zone_id"), zoneId)
                .build();
        DynamicMessage response = channel.call(WarZoneMethods.ROUTE, request);
        Descriptors.Descriptor responseDescriptor = response.getDescriptorForType();
        String status = ((Descriptors.EnumValueDescriptor) response.getField(
                WarZoneProto.field(responseDescriptor, "status"))).getName();
        long snapshotVersion = (Long) response.getField(
                WarZoneProto.field(responseDescriptor, "snapshot_version"));
        String message = (String) response.getField(WarZoneProto.field(responseDescriptor, "message"));
        WarZoneRef ref = null;
        Descriptors.FieldDescriptor warZoneField = WarZoneProto.field(responseDescriptor, "war_zone");
        if (response.hasField(warZoneField)) {
            ref = WarZoneSnapshotCodec.toWarZone((DynamicMessage) response.getField(warZoneField)).ref();
        }
        return new RouteReply(RouteReply.Status.valueOf(status), snapshotVersion, ref, message);
    }

    @Override
    public void close() {
        channel.close();
    }

    private static SnapshotReply snapshotReply(DynamicMessage response) {
        Descriptors.Descriptor descriptor = response.getDescriptorForType();
        String status = ((Descriptors.EnumValueDescriptor) response.getField(
                WarZoneProto.field(descriptor, "status"))).getName();
        String message = (String) response.getField(WarZoneProto.field(descriptor, "message"));
        Descriptors.FieldDescriptor snapshotField = WarZoneProto.field(descriptor, "snapshot");
        WarZoneSnapshot snapshot = null;
        if (response.hasField(snapshotField)) {
            snapshot = WarZoneSnapshotCodec.toSnapshot((DynamicMessage) response.getField(snapshotField));
        }
        return new SnapshotReply(SnapshotReply.Status.valueOf(status), snapshot, message);
    }

    /**
     * 取快照的结果。
     *
     * @param status   {@code OK} 之外都是「正常但不可用」，不是故障
     * @param snapshot {@code status=OK} 时必有
     */
    public record SnapshotReply(Status status, WarZoneSnapshot snapshot, String message) {

        public enum Status {
            OK,
            /** 该时刻没有任何可用版本（要拦住相关活动，不能当成「空战区」）。 */
            NOT_PUBLISHED,
            /** 指定版本不存在（不能退化成「用最新版本」）。 */
            VERSION_NOT_FOUND
        }

        public boolean ok() {
            return status == Status.OK;
        }
    }

    /**
     * 反向索引的结果。
     *
     * @param ref {@code status=OK} 时非 null；{@code EXCLUDED} 时为 null（合法结果）
     */
    public record RouteReply(Status status, long snapshotVersion, WarZoneRef ref, String message) {

        public enum Status {
            OK,
            NOT_PUBLISHED,
            /** 该服被排除在本版本之外（不是错误）。 */
            EXCLUDED
        }

        public boolean routed() {
            return status == Status.OK && ref != null;
        }
    }

    /** 把快照展开成 zoneId 列表（升序），便于比对「成员是否一致」。 */
    public static List<Integer> members(WarZoneSnapshot snapshot) {
        List<Integer> all = new ArrayList<>();
        for (WarZone warZone : snapshot.warZones()) {
            all.addAll(warZone.zoneIds());
        }
        all.sort(Integer::compare);
        return all;
    }

    /** 把 {@link SnapshotReply} 的状态折成「有 / 没有」；传输故障由 {@link RpcChannel} 抛出，不在这里处理。 */
    private static final class ClientSource implements WarZoneSnapshotSource {

        private final WarZoneQueryClient client;

        private ClientSource(WarZoneQueryClient client) {
            this.client = client;
        }

        @Override
        public Optional<WarZoneSnapshot> latest(String purpose) {
            SnapshotReply reply = client.latest(purpose);
            if (reply.status() == SnapshotReply.Status.OK) {
                return Optional.ofNullable(reply.snapshot());
            }
            if (reply.status() == SnapshotReply.Status.NOT_PUBLISHED) {
                return Optional.empty();
            }
            // latest 查询只有 OK / NOT_PUBLISHED 两种结论；出现第三种说明协议或服务端实现漂移了。
            throw new IllegalStateException("latest 查询返回了不该出现的状态：" + reply.status()
                    + " - " + reply.message());
        }

        @Override
        public Optional<WarZoneSnapshot> version(String purpose, long snapshotVersion) {
            SnapshotReply reply = client.snapshotOfVersion(purpose, snapshotVersion);
            if (reply.status() == SnapshotReply.Status.OK) {
                return Optional.ofNullable(reply.snapshot());
            }
            // VERSION_NOT_FOUND = 没有这个版本；NOT_PUBLISHED = 该用途从未发布 —— 两者都是「没有」。
            return Optional.empty();
        }
    }
}