package com.zyd.game.crossserver;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;
import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.LeaseGrant;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;

/**
 * <b>租约心跳与归属同步</b>：每次 {@link #tick(long)} 做三件事 —— 注册/心跳、续租、按结论调整本地状态。
 *
 * <p><b>顺序不能变</b>：先判「本地是否已经该自裁」，再续租。
 * 反过来的话，一次卡了 20 秒的续租会在返回后排到队尾，而在这 20 秒里进程仍在接客 ——
 * 与此同时控制面可能已经把租约判给别的节点。先自裁再续，最坏情况是多停一次业务，
 * 而不是两台同时写。
 *
 * <p><b>续租失败不等于自裁</b>：一次传输异常只记日志、不重置 {@code lastRenewOkAtMs}；
 * 真正的自裁时机由 {@link LeaseRegistry#leaseStaleLocally(long, long)} 决定。
 *
 * <p><b>并发</b>：由单线程调度调用；{@code generation} 用 volatile 保存（初始化路径会写它）。
 */
public final class CrossShardCoordinator {

    /** 控制面端口（P4 用 {@code peer.proto} 实现；用例用替身）。 */
    public interface ControlPort {

        /** 注册 / 心跳；返回服务端确认的节点信息（代次只前进）。 */
        CrossNodeInfo register(CrossNodeInfo self);

        /** 续租一批分片；返回每条的最新状态与指令。 */
        List<LeaseGrant> renew(String nodeId, long generation, List<ShardKey> shards, long nowMs);

        /**
         * 本节点当前应承接的全部分片（含成员区服）。
         *
         * <p>为什么要把成员区服一起给：租约只说「这一组归你」，创建 {@link WarZoneUnit} 还需要
         * 「这一组有哪些服」。控制面同时持有内层（战区快照）与外层（承载方案），组装一次给出，
         * 宿主就不必再多发两次查询、也不必自己拼接两个版本号。
         */
        List<ShardAssignment> assignmentsOf(String nodeId);

        /** 原主刷库完成后的交接握手；返回切换后的代次（未切换返回空）。 */
        Optional<Long> reportFlushed(ShardKey key, long ownerEpoch, String stateDigest);

        /**
         * 交接对账不通过：请控制面把这一组退回给交接前的持有者（代次再 +1）。
         *
         * @return 回退后的持有者节点 id；控制面拒绝（代次不符 / 没有原主）返回空
         */
        Optional<String> revertHandoff(ShardKey key, long ownerEpoch, String nodeId, String reason);

        /**
         * 控制面当前登记的节点目录（全部池）。
         *
         * <p>启动自检用：把本进程配置里的地址与「控制面记得的本节点地址」比一次，
         * 不一致时现象是「节点在目录里但连不上」，而这条现象在日志里分散在两侧、很难归因。
         * 默认返回空表示「这个实现不提供目录」（用例替身不必实现）。
         */
        default List<CrossNodeInfo> nodeDirectory() {
            return List.of();
        }
    }

    /**
     * 一条分片指派的完整描述。
     *
     * @param lease   租约（第三元组 + 代次）
     * @param zoneIds 该逻辑战区的成员区服（升序）
     */
    public record ShardAssignment(ShardLease lease, List<Integer> zoneIds) {

        public ShardAssignment {
            Objects.requireNonNull(lease, "lease");
            Objects.requireNonNull(zoneIds, "zoneIds");
            zoneIds = List.copyOf(zoneIds);
        }
    }

    /** 状态变化的出口（宿主实现：装载 / 收尾刷库 / 自裁）。 */
    public interface Listener {

        /** 获得（或继续持有）一个组。重复调用必须幂等。 */
        void onGranted(ShardLease lease);

        /** 控制面要求交接：停接客 → 排空 → 刷库 → 上报。 */
        void onDrain(ShardLease lease);

        /** 控制面判定本节点不再是主：立刻停写（不刷库）。 */
        void onFence(ShardLease lease);

        /** 本地提前自裁：先停掉全部业务，再看能不能续上。 */
        void onLocallyFenced();
    }

    public static final String EVENT_RENEW_FAILED = "cross.lease.renew.failed";

    public static final String EVENT_LOCAL_FENCE = "cross.lease.fence.local";

    public static final String EVENT_FENCE = "cross.lease.fenced";

    public static final String EVENT_MISSING_ZONES = "crossserver.shard.missing.zones";

    /** 静态配置与控制面登记的地址不一致：启动期失败，不等某次调用超时才发现。 */
    public static final String EVENT_NODE_ADDRESS_CONFLICT = "crossserver.node.address.conflict";

    private final String nodeId;

    private final long fenceLeadMs;

    private final ControlPort control;

    private final LeaseRegistry leases;

    private final Listener listener;

    private final LogSink logSink;

    private final java.util.function.LongSupplier clockMs;

    private volatile long generation = 1L;

    /** 拿指派的上限间隔；实际间隔还要受租约 TTL 约束，见 {@link #assignmentsRefreshMs()}。 */
    private static final long ASSIGNMENTS_REFRESH_MS = 30_000L;

    private volatile CrossNodeInfo self;

    /** 上次向控制面要「我该接哪些分片」的时刻：光续租发现不了新分片。 */
    private long lastAssignmentsRefreshAtMs = -ASSIGNMENTS_REFRESH_MS;

    /** 分片 → 成员区服（创建单元要用；随续租/新授予刷新）。 */
    private final Map<ShardKey, List<Integer>> zoneIdsByShard = new java.util.concurrent.ConcurrentHashMap<>();

    public CrossShardCoordinator(String nodeId, long fenceLeadMs, ControlPort control, LeaseRegistry leases,
                                 Listener listener, LogSink logSink, java.util.function.LongSupplier clockMs) {
        this.nodeId = Objects.requireNonNull(nodeId, "nodeId");
        if (fenceLeadMs <= 0) {
            throw new IllegalArgumentException("fenceLeadMs 必须为正：" + fenceLeadMs);
        }
        this.fenceLeadMs = fenceLeadMs;
        this.control = Objects.requireNonNull(control, "control");
        this.leases = Objects.requireNonNull(leases, "leases");
        this.listener = Objects.requireNonNull(listener, "listener");
        this.logSink = Objects.requireNonNull(logSink, "logSink");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    }

    public long generation() {
        return generation;
    }

    /** 启动时：确认代次并登记初始分片（已授予的才登记）。 */
    public void bootstrap(CrossNodeInfo self) {
        this.self = Objects.requireNonNull(self, "self");
        try {
            // 必须在 register 之前查：register 会就地覆盖本节点那一行，之后再比永远是「一致」。
            verifyRegisteredAddress(self);
        } catch (RuntimeException e) {
            // 地址对不上是部署错误：继续装载只会让调用方一直连不上，宁可启动期就暴露。
            logSink.log(LogLevel.ERROR, EVENT_NODE_ADDRESS_CONFLICT, Logs.fields(
                    "nodeId", nodeId,
                    "error", e.getMessage(),
                    "action", "拒绝启动：把配置里的 advertiseHost/listenPort 与控制面登记对齐后再起"));
            throw e;
        }
        CrossNodeInfo confirmed = control.register(withGeneration(self, generation));
        generation = confirmed.generation();
        for (ShardAssignment assignment : control.assignmentsOf(nodeId)) {
            ShardLease lease = assignment.lease();
            zoneIdsByShard.put(lease.key(), assignment.zoneIds());
            if (lease.state() == com.zyd.game.misc.warzone.placement.LeaseState.RELEASED) {
                continue;
            }
            leases.apply(lease);
            listener.onGranted(lease);
        }
    }

    /**
     * 某个组的成员区服（升序）。
     *
     * <p>为什么可能要先刷新：续租只回答「归不归你」，不回答「包含哪些服」。新获得一个组时
     * （例如上一台机器挂了由本机接管），本机此前没有这份映射，需要向控制面再要一次。
     * 缓存为空或组未知时刷新一次；仍未知返回空列表（调用方应当拒绝装载并告警）。
     */
    public List<Integer> zoneIdsOf(ShardKey key) {
        List<Integer> cached = zoneIdsByShard.get(key);
        if (cached != null) {
            return cached;
        }
        refreshAssignments();
        return zoneIdsByShard.getOrDefault(key, List.of());
    }

    /**
     * 「拿指派」的轮询间隔。
     *
     * <p>新主在交接完成后只能靠 {@link ControlPort#assignmentsOf(String)} 发现新组；而控制面
     * 故障接管巡检会在「新租约到期 + 宽限期」后把没人续的组判过期并切回旧主。若轮询间隔长于
     * 这段窗口，新主还没来得及发现这一组，看门狗就已经把它切走了（四进程切主用例实测：
     * TTL 15s + 宽限 10s 的窗口 25s，而固定 30s 轮询必然输给它）。因此间隔取
     * 「30s 与租约 TTL 的一半」中的较小者：TTL 越大越接近原值，TTL 很小时也总能在看门狗动手前发现新组。
     */
    private long assignmentsRefreshMs() {
        long halfTtl = leases.leaseTtlMs() / 2;
        return Math.min(ASSIGNMENTS_REFRESH_MS, Math.max(1_000L, halfTtl));
    }

    private void refreshAssignments() {
        try {
            for (ShardAssignment assignment : control.assignmentsOf(nodeId)) {
                ShardKey key = assignment.lease().key();
                zoneIdsByShard.putIfAbsent(key, assignment.zoneIds());
                if (leases.entry(key).isPresent()) {
                    continue;
                }
                if (assignment.lease().state() == com.zyd.game.misc.warzone.placement.LeaseState.RELEASED) {
                    continue;
                }
                leases.apply(assignment.lease());
                listener.onGranted(assignment.lease());
            }
        } catch (RuntimeException e) {
            logSink.log(LogLevel.WARN, EVENT_RENEW_FAILED, Logs.fields(
                    "nodeId", nodeId, "error", "刷新分片指派失败：" + e.getClass().getSimpleName()
                            + " - " + e.getMessage()));
        }
    }

    /**
     * 一轮心跳。
     *
     * @return 本轮处理的续租结论条数（0 = 没有分片或调用失败）
     */
    public int tick(long nowMs) {
        if (self == null) {
            throw new IllegalStateException("tick 之前必须先调 bootstrap：否则心跳没有可注册的身份");
        }
        if (leases.leaseStaleLocally(nowMs, fenceLeadMs) && !leases.allFenced()) {
            leases.fenceAll();
            listener.onLocallyFenced();
            logSink.log(LogLevel.WARN, EVENT_LOCAL_FENCE, Logs.fields(
                    "nodeId", nodeId,
                    "reason", "距上次成功续租已到「TTL 减去提前量」：先停业务，再看能否续上",
                    "leaseTtlMs", leases.leaseTtlMs(),
                    "fenceLeadMs", fenceLeadMs));
        }

        List<ShardKey> keys = leases.keys();
        if (keys.isEmpty() || nowMs - lastAssignmentsRefreshAtMs >= assignmentsRefreshMs()) {
            // 光续租是发现不了新分片的：续租只回答「这些组还归不归你」，
            // 而「又派了哪些新组给你」必须问 assignmentsOf。
            refreshAssignments();
            lastAssignmentsRefreshAtMs = nowMs;
            keys = leases.keys();
        }
        if (keys.isEmpty()) {
            // 仍然没有分片：只做心跳（控制面要靠它判断这台机器活着）。
            generation = control.register(withGeneration(self, generation)).generation();
            // 心跳也是一次成功的控制面往返：把「上次成功联系」推前。
            // 否则一组都没有的这段时间里时钟一直冻着，等控制面把某一组还回来时，
            // 下一轮会立刻按「续租早已过期」把刚拿到的组自裁掉。
            leases.markRenewOk(nowMs);
            return 0;
        }

        List<LeaseGrant> grants;
        try {
            grants = control.renew(nodeId, generation, keys, nowMs);
        } catch (RuntimeException e) {
            // 不更新 lastRenewOkAtMs：让「本地提前自裁」按剩余时间生效。
            logSink.log(LogLevel.WARN, EVENT_RENEW_FAILED, Logs.fields(
                    "nodeId", nodeId,
                    "shards", keys.size(),
                    "error", e.getClass().getSimpleName() + " - " + e.getMessage()));
            return 0;
        }
        leases.markRenewOk(nowMs);

        for (LeaseGrant grant : grants) {
            applyGrant(grant);
        }
        return grants.size();
    }

    private void applyGrant(LeaseGrant grant) {
        ShardLease lease = grant.lease();
        if (grant.granted()) {
            leases.apply(lease);
            listener.onGranted(lease);
            return;
        }
        switch (grant.directive()) {
            case DRAIN -> {
                leases.apply(lease);
                listener.onDrain(lease);
            }
            case FENCE, NONE -> {
                leases.fence(lease.key());
                listener.onFence(lease);
                logSink.log(LogLevel.WARN, EVENT_FENCE, Logs.fields(
                        "purpose", lease.purpose(),
                        "snapshotVersion", lease.snapshotVersion(),
                        "groupIndex", lease.groupIndex(),
                        "ownerEpoch", lease.ownerEpoch(),
                        "reason", grant.reason()));
            }
        }
    }

    /** 上报刷库完成（宿主在 {@code DRAIN → flush} 之后调用），并带上对账摘要。 */
    public Optional<Long> reportFlushed(ShardKey key, long ownerEpoch, String stateDigest) {
        return control.reportFlushed(key, ownerEpoch, stateDigest);
    }

    /** 对账不通过：请求控制面退回给交接前的持有者。 */
    public Optional<String> revertHandoff(ShardKey key, long ownerEpoch, String reason) {
        return control.revertHandoff(key, ownerEpoch, nodeId, reason);
    }

    /** 分片卸载后从本地视角移除（不再参与续租）。 */
    public void forget(ShardKey key) {
        leases.remove(key);
    }

    /** 供宿主在测试/诊断里读到「现在几点」（与调度用同一时钟源）。 */
    public long nowMs() {
        return clockMs.getAsLong();
    }

    /** 当前登记的组（诊断）。 */
    public List<ShardKey> shards() {
        return new ArrayList<>(leases.keys());
    }

    private static CrossNodeInfo withGeneration(CrossNodeInfo self, long generation) {
        return new CrossNodeInfo(self.nodeId(), self.role(), self.status(), self.nodePools(),
                self.enabledPurposes(), self.weight(), self.host(), self.port(), generation);
    }

    /**
     * 启动自检：控制面登记的「本节点地址」必须与本次配置一致。
     *
     * <p>不一致的典型场景是换了机器只改了一侧（配置改了、库里旧行还在，或相反），
     * 现象是「能查到节点但连不上」。这里把两份来源对齐成一次可断言的检查。
     * 控制面没有这个节点（首次注册）或实现不提供目录时视为通过。
     *
     * @throws IllegalStateException 地址或端口不一致
     */
    private void verifyRegisteredAddress(CrossNodeInfo self) {
        List<CrossNodeInfo> directory = control.nodeDirectory();
        for (CrossNodeInfo registered : directory) {
            if (!registered.nodeId().equals(self.nodeId())) {
                continue;
            }
            List<String> mismatches = new ArrayList<>();
            if (!registered.host().equals(self.host())) {
                mismatches.add("host：配置=" + self.host() + "，控制面登记=" + registered.host());
            }
            if (registered.port() > 0 && self.port() > 0 && registered.port() != self.port()) {
                mismatches.add("port：配置=" + self.port() + "，控制面登记=" + registered.port());
            }
            if (!mismatches.isEmpty()) {
                throw new IllegalStateException("节点 " + self.nodeId() + " 的地址与配置不一致："
                        + String.join("；", mismatches));
            }
            return;
        }
    }
}