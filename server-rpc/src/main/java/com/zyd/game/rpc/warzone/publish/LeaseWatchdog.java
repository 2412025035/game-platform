package com.zyd.game.rpc.warzone.publish;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;
import com.zyd.game.misc.warzone.placement.LeaseState;
import com.zyd.game.misc.warzone.placement.PlacementPublishResult;
import com.zyd.game.misc.warzone.placement.ShardLease;

/**
 * <b>故障接管巡检</b>：定期把「过期的 ACTIVE 租约」交给备节点，并把承载方案对齐。
 *
 * <p><b>两步必须都做</b>：先改租约（事实），再重发方案（意图）。只改租约会让下一个节点
 * 按方案续租时发现自己不在方案里而拒绝接活；只改方案则旧节点仍然合法（租约没推进）。
 *
 * <p><b>为什么要宽限期</b>：节点可能只是 Full GC 或一次网络抖动。没有宽限期时一次 3 秒的停顿
 * 就会触发切主，而切主本身要刷库（比 GC 更慢），于是抖动被放大成双倍停服。
 *
 * <p><b>并发</b>：{@link #tick(long)} 由单线程调度调用；内部依赖的对象都是线程安全的。
 * 并发重复调用是安全的（租约改主带代次乐观锁，后到的会失败并被跳过）。
 */
public final class LeaseWatchdog {

    /** 巡检参数。 */
    public record Config(long graceMs, int batchSize, long leaseTtlMs) {

        public Config {
            if (graceMs < 0) {
                throw new IllegalArgumentException("graceMs 不能为负：" + graceMs);
            }
            if (batchSize <= 0) {
                throw new IllegalArgumentException("batchSize 必须为正：" + batchSize);
            }
            if (leaseTtlMs <= 0) {
                throw new IllegalArgumentException("leaseTtlMs 必须为正：" + leaseTtlMs);
            }
        }
    }

    public static final String EVENT_FAILOVER = "cross.failover.switched";

    public static final String EVENT_NO_CANDIDATE = "cross.failover.no_candidate";

    public static final String EVENT_REPUBLISH_FAILED = "cross.failover.republish_failed";

    private static final String OPERATOR = "system:auto-failover";

    private final LeaseManager leases;

    private final PlacementPublisher publisher;

    private final LogSink logSink;

    private final Config config;

    public LeaseWatchdog(LeaseManager leases, PlacementPublisher publisher, LogSink logSink, Config config) {
        this.leases = Objects.requireNonNull(leases, "leases");
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        this.logSink = Objects.requireNonNull(logSink, "logSink");
        this.config = Objects.requireNonNull(config, "config");
    }

    /**
     * 扫一轮。
     *
     * @return 本轮成功切主的组数
     */
    public int tick(long nowMs) {
        List<ShardLease> expired = leases.expired(nowMs, config.graceMs(), config.batchSize());
        int switched = 0;
        for (ShardLease lease : expired) {
            Optional<String> target = leases.chooseFailoverTarget(lease.key(), lease.ownerNodeId());
            if (target.isEmpty()) {
                // 没备可用是「需要人介入」的事件：静默跳过会让分片长期无主而没人知道。
                logSink.log(LogLevel.ERROR, EVENT_NO_CANDIDATE, Logs.fields(
                        "purpose", lease.purpose(),
                        "snapshotVersion", lease.snapshotVersion(),
                        "groupIndex", lease.groupIndex(),
                        "previousOwner", lease.ownerNodeId(),
                        "reason", "没有可接管的 UP 节点（需扩容或手工指定）"));
                continue;
            }
            Optional<ShardLease> moved = leases.forceSwitchover(lease.key(), lease.ownerEpoch(), target.get(), nowMs);
            if (moved.isEmpty()) {
                // 乐观锁失败：别的巡检/运维已经处理过这一组。继续处理下一个，不当错误。
                continue;
            }
            switched++;
            logSink.log(LogLevel.WARN, EVENT_FAILOVER, Logs.fields(
                    "purpose", lease.purpose(),
                    "snapshotVersion", lease.snapshotVersion(),
                    "groupIndex", lease.groupIndex(),
                    "from", lease.ownerNodeId(),
                    "to", moved.get().ownerNodeId(),
                    "ownerEpoch", moved.get().ownerEpoch(),
                    "state", moved.get().state()));
            Optional<PlacementPublishResult> republished = publisher.republishOwner(lease.key(),
                    moved.get().ownerNodeId(), moved.get().ownerEpoch(), OPERATOR);
            boolean aligned = republished.isPresent()
                    && (republished.get().placementVersion() > 0);
            if (!aligned) {
                logSink.log(LogLevel.ERROR, EVENT_REPUBLISH_FAILED, Logs.fields(
                        "purpose", lease.purpose(),
                        "snapshotVersion", lease.snapshotVersion(),
                        "groupIndex", lease.groupIndex(),
                        "owner", moved.get().ownerNodeId(),
                        "reason", republished.isEmpty() ? "承载方案不存在或组不在方案里" : republished.get().reason()));
            }
        }
        return switched;
    }

    /** 某节点当前是否仍合法持有该组（跨服宿主收到请求时的本地快速判定用）。 */
    public boolean stillOwner(ShardLease lease, String nodeId, long epoch) {
        return lease.heldBy(nodeId, epoch) && lease.state() != LeaseState.RELEASED;
    }
}
