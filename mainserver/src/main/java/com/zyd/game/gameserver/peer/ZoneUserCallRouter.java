package com.zyd.game.gameserver.peer;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.Supplier;

import com.zyd.game.gameserver.zone.config.ZoneTopologySnapshot;
import com.zyd.game.gameserver.zone.config.ZoneUserIdCodec;
import com.zyd.game.gameserver.zone.placement.PlacementSnapshot;
import com.zyd.game.gameserver.zone.placement.PlacementState;
import com.zyd.game.gameserver.zone.placement.PlacementStats;
import com.zyd.game.gameserver.zone.placement.UnitPlacement;

/**
 * <b>按玩家 id 自动推导跨进程目标</b>：{@code userId → 原始区号 → 合服单元 → nodeId → peerHostPort}。
 *
 * <h2>为什么不再需要运维手填 {@code zonePeers}</h2>
 * 玩家 id 自带十进制区号前缀（{@code userId = originZoneId * 10_000_000 + seq}），
 * 区号 → 单元来自拓扑快照，单元 → 节点来自 {@code ZoneResource.NodeId}，节点 → 地址来自
 * {@code nodeconfig}。这四步都有唯一真源，再维护一份「区 → 机器」的手工表只会漂移 ——
 * 而漂移的表现是「GM 踢人报不在线，人其实在线」。
 *
 * <h2>为什么依赖 {@code Supplier} 而不是构造期取一次</h2>
 * 快照随热更整份替换。构造期把快照存住，热更后仍在用旧拓扑 —— 表现是「新服的玩家永远
 * 查不到路由」，而日志里没有任何异常。每次路由现取，热更立刻生效。
 *
 * <h2>三种结果必须分开（绝不静默广播或回落成「不在线」）</h2>
 * <ul>
 *   <li><b>解析出唯一节点</b> → 只返回那一台的 {@code peerHostPort}；</li>
 *   <li><b>userId 不是合法编码 / 区号查不到单元</b> → {@code UNKNOWN_LOCATION}
 *       （配了 {@code fallbackPeers} 时退回候选清单；那是「问所有服」，不是猜一个地址）；</li>
 *   <li><b>单元 {@code NodeId} 为 0 / 未登记 / {@code nodeconfig} 里没有该节点的
 *       {@code peerHostPort}</b> → {@code NO_ROUTE}，明细里带
 *       {@code userId} / {@code originZoneId} / {@code unitId} / {@code nodeId}，运维据此补库。</li>
 * </ul>
 *
 * <p><b>命中本机节点返回空列表</b>（= 只问本地）：{@code UserCallDispatcher} 已经先问过本地，
 * 那时没踢到说明这个人不在本进程；再把自己的 {@code peerHostPort} 当对端去调，等于自己通过网络调自己。
 *
 * <h2>归属快照优先（P0 只读）</h2>
 * 有 {@code PlacementSnapshot} 时先问它：{@code ACTIVE} / {@code DRAINING} / {@code FLUSHED}
 * 按它给的 {@code ownerNodeId} 路由；{@code FENCED} / 无主直接报 {@code NOT_OWNER}，
 * <b>不回落到静态 {@code ZoneResource.NodeId}</b>（静态可能还指着已失权的旧主）。
 * 没有该单元的快照记录时才走静态口径，并计入 {@code routedToStaticFallback}。
 *
 * <p><b>并发</b>：不可变（final 字段），可跨线程共享；两个 {@code Supplier} 必须线程安全。
 */
public final class ZoneUserCallRouter implements UserCallRouter {

    /** 知道用户属于哪个单元，但拿不到那个节点的互调地址（配置/数据问题，重发不会变好）。 */
    public static final String REASON_NO_ROUTE = "NO_ROUTE";

    /** 连「属于哪个单元」都不知道（id 非法 / 区号未登记 / 快照不可用），且没有候选清单。 */
    public static final String REASON_UNKNOWN_LOCATION = "UNKNOWN_LOCATION";

    /**
     * 归属快照明确表示该单元当前不可路由（{@code FENCED} / 无主）。
     *
     * <p><b>为什么不回落到静态 {@code ZoneResource.NodeId}</b>：静态口径可能还指着旧主，
     * 而旧主已经被栅栏（fence）停写。回落等于把流量送回一个明确失权的进程，
     * 症状是「调用成功发出、对端一直拒绝」，比直接报 {@code NOT_OWNER} 难查。
     */
    public static final String REASON_NOT_OWNER = "NOT_OWNER";

    private final Supplier<ZoneTopologySnapshot> snapshots;

    /** 本进程节点 id；{@code <= 0} 表示未知（此时不做「本机」短路）。 */
    private final int localNodeId;

    /** 解析不出位置时按顺序问的候选（可为空；空则抛 {@code UNKNOWN_LOCATION}）。 */
    private final List<String> fallbackPeers;

    /** 归属快照（P0 只读）；返回 {@code null} = 没有接入，走静态口径。 */
    private final Supplier<PlacementSnapshot> placements;

    /** 路由计数（可为空 = 不计数）；只在失败/分流点累加，不在每条路由上写日志。 */
    private final PlacementStats placementStats;

    /**
     * 旧口径：没有归属快照，按 {@code ZoneResource.NodeId} 推导（P0 默认行为）。
     *
     * @param snapshots     当前拓扑快照的提供者（不能返回 {@code null}；热更后要能看到新快照）
     * @param localNodeId   本进程节点 id（{@code NodeIdConfig}）；{@code <= 0} = 未知
     * @param fallbackPeers 解析不出位置时的候选清单（{@code null} / 空 = 直接报 {@code UNKNOWN_LOCATION}）
     */
    public ZoneUserCallRouter(Supplier<ZoneTopologySnapshot> snapshots, int localNodeId,
                              List<String> fallbackPeers) {
        this(snapshots, localNodeId, fallbackPeers, () -> null, null);
    }

    /**
     * 带归属快照的构造。
     *
     * @param placements     归属快照提供者；返回 {@code null} 或空快照时走静态口径
     * @param placementStats 路由计数；{@code null} = 不计数
     */
    public ZoneUserCallRouter(Supplier<ZoneTopologySnapshot> snapshots, int localNodeId,
                              List<String> fallbackPeers, Supplier<PlacementSnapshot> placements,
                              PlacementStats placementStats) {
        this.snapshots = Objects.requireNonNull(snapshots, "snapshots");
        this.localNodeId = localNodeId;
        this.fallbackPeers = fallbackPeers == null ? List.of() : List.copyOf(fallbackPeers);
        this.placements = placements == null ? () -> null : placements;
        this.placementStats = placementStats;
    }

    @Override
    public List<String> candidates(long userId) {
        ZoneTopologySnapshot snapshot = snapshots.get();
        if (snapshot == null) {
            throw new NoRouteException(REASON_UNKNOWN_LOCATION,
                    "拓扑快照为 null（区服还没加载完？）：userId=" + userId);
        }
        int originZoneId;
        try {
            originZoneId = ZoneUserIdCodec.originZoneIdOf(userId);
        } catch (IllegalArgumentException invalidUserId) {
            return fallbackOrThrow(REASON_UNKNOWN_LOCATION,
                    "userId=" + userId + " 不是合法的十进制区号编码（" + invalidUserId.getMessage() + "）");
        }
        OptionalInt unitId = snapshot.unitIdOfUserAnywhere(userId);
        if (unitId.isEmpty()) {
            return fallbackOrThrow(REASON_UNKNOWN_LOCATION,
                    "userId=" + userId + " originZoneId=" + originZoneId
                            + " 查不到所属合服单元（区号未登记，且没有合服重定向）");
        }
        int unit = unitId.getAsInt();

        // 归属快照优先：它回答「这个单元现在归谁、还能不能接流量」。
        // UNKNOWN（控制面还没结论 / 节点 id 未回填）按「没有归属快照」处理，回落到静态口径 ——
        // 这样 P0 对 ZoneResource.NodeId=0 的结论与接入前一致（NO_ROUTE，而不是 NOT_OWNER）。
        UnitPlacement placement = placementOf(unit);
        if (placement != null && placement.state() != PlacementState.UNKNOWN) {
            if (placementStats != null) {
                placementStats.markRoutedToPlacement();
            }
            if (!placement.isRoutable()) {
                if (placementStats != null) {
                    placementStats.markDeniedNotOwner();
                }
                throw new NoRouteException(REASON_NOT_OWNER,
                        "userId=" + userId + " originZoneId=" + originZoneId + " unitId=" + unit
                                + " ownerNodeId=" + placement.ownerNodeId()
                                + " state=" + placement.state().name()
                                + "（归属快照显示该单元当前不可路由：等切主完成或修归属，不要重试原命令）");
            }
            if (placement.state() == PlacementState.DRAINING
                    || placement.state() == PlacementState.FLUSHED) {
                if (placementStats != null) {
                    placementStats.markRoutedToDraining();
                }
            }
            return routeTo(placement.ownerNodeId(), snapshot, userId, originZoneId, unit, "placement");
        }

        if (placementStats != null) {
            placementStats.markRoutedToStaticFallback();
        }
        OptionalInt nodeId = snapshot.nodeIdOfUnit(unit);
        if (nodeId.isEmpty() || nodeId.getAsInt() <= 0) {
            throw new NoRouteException(REASON_NO_ROUTE,
                    "userId=" + userId + " originZoneId=" + originZoneId + " unitId=" + unit
                            + " nodeId=" + (nodeId.isPresent() ? String.valueOf(nodeId.getAsInt()) : "未登记")
                            + "（ZoneResource.NodeId 未回填；补库后重发，不要重试原命令）");
        }
        return routeTo(nodeId.getAsInt(), snapshot, userId, originZoneId, unit, "static");
    }

    private UnitPlacement placementOf(int unitId) {
        PlacementSnapshot placementSnapshot = placements.get();
        if (placementSnapshot == null) {
            return null;
        }
        return placementSnapshot.placementOf(unitId).orElse(null);
    }

    private List<String> routeTo(int node, ZoneTopologySnapshot snapshot, long userId,
                                 int originZoneId, int unitId, String via) {
        if (localNodeId > 0 && node == localNodeId) {
            // 目标就在本进程：本地优先已经试过且没踢到，再走网络等于自己调自己。
            return List.of();
        }
        Optional<String> peer = snapshot.nodeDirectory().peerHostPortOf(node);
        if (peer.isEmpty()) {
            throw new NoRouteException(REASON_NO_ROUTE,
                    "userId=" + userId + " originZoneId=" + originZoneId + " unitId=" + unitId
                            + " nodeId=" + node + " via=" + via + " 在 nodeconfig 里查不到 peerHostPort"
                            + "（补节点目录后重发，不要重试原命令）");
        }
        return List.of(peer.get());
    }

    /** 有候选就退回候选（问所有服是安全的：不在的服会回 {@code USER_OFFLINE}），否则显式报原因。 */
    private List<String> fallbackOrThrow(String reason, String detail) {
        if (!fallbackPeers.isEmpty()) {
            return fallbackPeers;
        }
        throw new NoRouteException(reason, detail + "；且没有配置候选 peers（fallback）");
    }
}
