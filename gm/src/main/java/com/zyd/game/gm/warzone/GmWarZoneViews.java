package com.zyd.game.gm.warzone;

import java.util.ArrayList;
import java.util.List;

import com.zyd.game.misc.warzone.WarZone;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.GroupPlacement;
import com.zyd.game.misc.warzone.placement.PlacementSnapshot;
import com.zyd.game.misc.warzone.placement.ShardLease;

/**
 * GM 页面的只读视图（纯数据，不带任何控制面句柄）。
 *
 * <p><b>为什么不直接返回领域对象</b>：领域对象的构造期不变量与版本语义是给服务端用的；
 * 页面只需要「能展示的字段」，且不能因为内部字段改名就让前端一起坏。
 * 视图是显式的对外形状，改动要当成接口变更。
 */
public final class GmWarZoneViews {

    private GmWarZoneViews() {
    }

    /**
     * 一个已发布战区版本的摘要 + 分组。
     *
     * @param purpose          活动标识（战区分片的业务名）
     * @param periodKey        期标识（{@code 2026-W50} 这类；决定「下一期生效」落在哪一期）
     * @param snapshotVersion  战区版本号（发布时分配，只增）
     * @param directoryVersion 快照依据的服目录版本（用于回答「这份分组是按哪版服列表算的」）
     * @param ruleVersion      快照依据的规则版本
     * @param effectiveFromMs  生效起始时间戳（毫秒）
     * @param effectiveToMs    生效截止时间戳（毫秒）
     * @param digest           内容摘要（同一份分组在任何进程算出同一个值）
     * @param groups           逻辑战区列表（组号 + 成员服 + 成员资源）
     */
    public record WarZoneVersion(String purpose, String periodKey, long snapshotVersion, long directoryVersion,
                                 long ruleVersion, long effectiveFromMs, long effectiveToMs, String digest,
                                 List<Group> groups) {

        public static WarZoneVersion of(WarZoneSnapshot snapshot) {
            List<Group> groups = new ArrayList<>(snapshot.warZones().size());
            for (WarZone warZone : snapshot.warZones()) {
                groups.add(new Group(warZone.ref().groupIndex(), warZone.zoneIds(), warZone.resourceIds()));
            }
            return new WarZoneVersion(snapshot.purpose(), snapshot.periodKey(), snapshot.snapshotVersion(),
                    snapshot.directoryVersion(), snapshot.ruleVersion(), snapshot.effectiveFromMs(),
                    snapshot.effectiveToMs(), snapshot.digest(), List.copyOf(groups));
        }
    }

    /**
     * 一个逻辑战区的成员。
     *
     * <p>组内的服/资源不允许再拆开承载：承载体要么整组在，要么整组不在。
     *
     * @param groupIndex  组号（同一 purpose + snapshotVersion 内唯一）
     * @param zoneIds     成员服 id 列表
     * @param resourceIds 成员资源 id 列表（与 {@code zoneIds} 同源的哈希/合并单元）
     */
    public record Group(int groupIndex, List<Integer> zoneIds, List<Integer> resourceIds) {
    }

    /**
     * 一个逻辑战区的承载归属。
     *
     * @param groupIndex  组号
     * @param ownerNodeId 当前承载节点 id
     * @param ownerEpoch  当前代次（换主即 +1，业务写入用它做栅栏）
     */
    public record PlacementGroup(int groupIndex, String ownerNodeId, long ownerEpoch) {

        static PlacementGroup of(GroupPlacement placement) {
            return new PlacementGroup(placement.groupIndex(), placement.ownerNodeId(), placement.ownerEpoch());
        }
    }

    /**
     * 一台跨服节点。
     *
     * @param nodeId          节点 id（归属关系的唯一引用键）
     * @param role            角色（{@code PRIMARY} / {@code STANDBY}）
     * @param status          状态（{@code UP} / {@code DOWN} / {@code DRAINING} 等）
     * @param pools           所属节点池
     * @param purposes        允许承载的活动
     * @param host            对外地址主机名或 IP
     * @param port            对外服务端口
     * @param generation      进程代次（重启即变，用于让迟到的旧注册失效）
     */
    public record Node(String nodeId, String role, String status, List<String> pools, List<String> purposes,
                       String host, int port, long generation) {

        public static Node of(CrossNodeInfo node) {
            return new Node(node.nodeId(), node.role().name(), node.status().name(),
                    List.copyOf(node.nodePools()), List.copyOf(node.enabledPurposes()),
                    node.host(), node.port(), node.generation());
        }
    }

    /**
     * 一条分片租约。
     *
     * @param purpose        活动标识
     * @param snapshotVersion 战区版本号
     * @param groupIndex     组号
     * @param ownerNodeId    当前持有者节点 id
     * @param ownerEpoch     当前代次
     * @param state          租约状态（{@code ACTIVE} / {@code MIGRATING} 等）
     * @param targetNodeId   迁移目标节点 id（不迁移时为空串）
     * @param expireAtMs     租约到期时间戳（毫秒；过期后由控制面重新分配）
     */
    public record Lease(String purpose, long snapshotVersion, int groupIndex, String ownerNodeId, long ownerEpoch,
                        String state, String targetNodeId, long expireAtMs) {

        public static Lease of(ShardLease lease) {
            return new Lease(lease.purpose(), lease.snapshotVersion(), lease.groupIndex(), lease.ownerNodeId(),
                    lease.ownerEpoch(), lease.state().name(), lease.targetNodeId(), lease.leaseExpireAtMs());
        }
    }

    /**
     * 承载看板：方案 + 节点目录 + 租约。
     *
     * <p>三者放一张视图里，是因为页面上要回答的是同一个问题 ——「这个组现在归谁、那台机器活着吗、
     * 租约什么时候到期」。分开三个接口会让页面自己拼接，而拼接错的时候没人能看出来。
     *
     * @param snapshotVersion  战区版本号
     * @param placementVersion 承载方案版本号
     * @param policyVersion    分配规则版本号
     * @param digest           承载方案内容摘要
     * @param groups           每组的归属
     * @param nodes            节点目录（页面用来判断「归属的那台机器还在不在」）
     * @param leases           相关租约（页面用来判断「什么时候到期」）
     */
    public record PlacementBoard(long snapshotVersion, long placementVersion, long policyVersion, String digest,
                                 List<PlacementGroup> groups, List<Node> nodes, List<Lease> leases) {

        public static PlacementBoard of(PlacementSnapshot placement, List<CrossNodeInfo> nodes,
                                        List<ShardLease> leases) {
            List<PlacementGroup> groups = new ArrayList<>(placement.placements().size());
            for (GroupPlacement group : placement.placements()) {
                groups.add(PlacementGroup.of(group));
            }
            List<Node> nodeViews = new ArrayList<>(nodes.size());
            for (CrossNodeInfo node : nodes) {
                nodeViews.add(Node.of(node));
            }
            List<Lease> leaseViews = new ArrayList<>(leases.size());
            for (ShardLease lease : leases) {
                leaseViews.add(Lease.of(lease));
            }
            return new PlacementBoard(placement.snapshotVersion(), placement.placementVersion(),
                    placement.policyVersion(), placement.digest(), List.copyOf(groups), List.copyOf(nodeViews),
                    List.copyOf(leaseViews));
        }
    }

    /**
     * 发布结论。
     *
     * @param published        是否真的发布成功（{@code false} 通常是乐观锁冲突，页面按冲突重试）
     * @param revision         发布后的大版本号
     * @param placementVersion 发布后的承载方案版本号
     * @param reason           结论说明（失败时给冲突原因）
     */
    public record PublishOutcome(boolean published, long revision, long placementVersion, String reason) {
    }

    /**
     * 切主结论。
     *
     * @param accepted    控制面是否接受（{@code false} 时看 {@code message}）
     * @param ownerEpoch  切主后的代次
     * @param ownerNodeId 切主后的承载节点 id
     * @param state       切主后的租约状态（正常是 {@code MIGRATING}，等新主接手）
     * @param message     结论说明
     */
    public record SwitchoverOutcome(boolean accepted, long ownerEpoch, String ownerNodeId, String state,
                                    String message) {
    }
}
