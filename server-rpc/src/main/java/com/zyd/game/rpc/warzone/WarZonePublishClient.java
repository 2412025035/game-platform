package com.zyd.game.rpc.warzone;

import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.publish.PublishResult;
import com.zyd.game.rpc.core.RpcChannel;

/**
 * 写面的客户端：<b>只有受控发布角色可以依赖本模块</b>。
 *
 * <p><b>它不提供任何读方法</b>：读走 {@link WarZoneQueryClient}。写面只做一件事 —— 提交发布。
 * 这不是为了「职责纯粹」，而是为了让「谁能发布」在依赖图上尽量一眼看得出来：
 * 引了本类的地方就是有发布权的调用点。合并成一个模块之后（见 {@code README.md} §2），
 * 这条不再是 classpath 保证，实际约束靠运行期三条（§3）。
 *
 * <p><b>冲突不抛异常</b>：{@link PublishResult#published()} 为 false 且带回当前修订号 ——
 * 调用方要重新读一遍再合并。做成异常会让客户端重试同一份过期请求，永远冲突。
 *
 * <p><b>并发</b>：底层 {@link RpcChannel} 线程安全。
 */
public final class WarZonePublishClient implements AutoCloseable {

    private final RpcChannel channel;

    private WarZonePublishClient(RpcChannel channel) {
        this.channel = channel;
    }

    /**
     * @param deadlineMs 单次调用超时；必须为正
     */
    public static WarZonePublishClient connect(String host, int port, long deadlineMs) {
        return new WarZonePublishClient(RpcChannel.connect(host, port, deadlineMs));
    }

    /**
     * 提交发布。
     *
     * @param effectiveFromMs  生效起点（可以在未来）
     * @param effectiveToMs    生效终点（不含）；-1 = 直到下一个版本
     * @param expectedRevision 调用方读到的当前修订号（乐观锁）
     * @param operator         操作来源（账号/工单号）；空字符串在本地就被拒绝
     */
    public PublishResult publish(PartitionPlan plan, long effectiveFromMs, long effectiveToMs,
                                 long expectedRevision, String operator) {
        return publish(plan, effectiveFromMs, effectiveToMs, expectedRevision, operator, false);
    }

    /**
     * 带强改意图的发布。
     *
     * @param force {@code true} = 允许同期重发 / 在生效期内替换（会把当前这一期切成两段）。
     *              <b>服务端会拒绝没有声明的强改</b>；这个参数就是那个「慎重」的开关，
     *              只在 GM 明确确认后由人工路径传 {@code true}，自动路径永远 {@code false}
     */
    public PublishResult publish(PartitionPlan plan, long effectiveFromMs, long effectiveToMs,
                                 long expectedRevision, String operator, boolean force) {
        DynamicMessage request = WarZonePublishCodec.toPublishRequest(plan.purpose(), plan, effectiveFromMs,
                effectiveToMs, expectedRevision, operator, force);
        DynamicMessage response = channel.call(WarZoneMethods.PUBLISH, request);
        Descriptors.Descriptor descriptor = response.getDescriptorForType();
        return new PublishResult(
                (Boolean) response.getField(WarZoneProto.field(descriptor, "published")),
                (Long) response.getField(WarZoneProto.field(descriptor, "revision")),
                (Long) response.getField(WarZoneProto.field(descriptor, "snapshot_version")),
                (String) response.getField(WarZoneProto.field(descriptor, "reason")));
    }

    @Override
    public void close() {
        channel.close();
    }
}