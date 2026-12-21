package com.zyd.game.rpc.warzone.store;

import static com.zyd.game.rpc.warzone.store.PlacementDbFixtures.NOW;
import static com.zyd.game.rpc.warzone.store.PlacementDbFixtures.TTL;
import static com.zyd.game.rpc.warzone.store.PlacementDbFixtures.group;
import static com.zyd.game.rpc.warzone.store.PlacementDbFixtures.plan;
import static com.zyd.game.rpc.warzone.store.PlacementDbFixtures.uniquePurpose;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import javax.sql.DataSource;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.CrossNodeRole;
import com.zyd.game.misc.warzone.placement.CrossNodeStatus;
import com.zyd.game.misc.warzone.placement.LeaseDirective;
import com.zyd.game.misc.warzone.placement.LeaseGrant;
import com.zyd.game.misc.warzone.placement.LeaseState;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;

/**
 * <b>分片租约的真实库契约</b>（{@code cross_shard_lease} + {@code cross_node_registry}）。
 *
 * <p>缺省跳过：需要 {@code -Dwarzone.db.properties}（回退 {@code -Dplatform.db.properties}），
 * 见 {@link TestDatabases}。
 *
 * <p><b>它钉住的是「栅栏令牌不会退」</b>，这是整套跨服架构唯一的正确性依赖：
 * <ol>
 *   <li>租约只颁给承载方案指派的节点（否则任何注册过的节点都能抢组）；</li>
 *   <li>续租不改代次（改了会让在跑的原主自己变成「旧主」）；</li>
 *   <li>过期接管代次 +1（旧主的迟到写被数据库拒绝）；</li>
 *   <li>交接是「置 MIGRATING → 原主刷库 → 交给目标，代次 +1」，中间任何一步代次不匹配就返回空；</li>
 *   <li>{@code alignWithPlacement} <b>只升不降</b>：用旧方案重发不能把代次退回去。</li>
 * </ol>
 */
public class JdbcShardLeaseStoreTest {

    private static final long SNAPSHOT = 9L;

    private static DataSource dataSource;

    private final List<String> purposes = new ArrayList<>();

    private final List<String> nodeIds = new ArrayList<>();

    private JdbcShardLeaseStore leases;

    private JdbcCrossNodeStore nodes;

    private JdbcPlacementStore placements;

    @BeforeClass
    public static void openDatabase() {
        dataSource = TestDatabases.platform();
    }

    @Before
    public void createStores() {
        leases = new JdbcShardLeaseStore(dataSource);
        nodes = new JdbcCrossNodeStore(dataSource);
        placements = new JdbcPlacementStore(dataSource, () -> NOW);
    }

    @After
    public void cleanUp() throws SQLException {
        for (String purpose : purposes) {
            PlacementDbFixtures.cleanUp(dataSource, purpose);
        }
        for (String nodeId : nodeIds) {
            PlacementDbFixtures.deleteNode(dataSource, nodeId);
        }
        purposes.clear();
        nodeIds.clear();
    }

    private String newPurpose(String prefix) {
        String purpose = uniquePurpose(prefix);
        purposes.add(purpose);
        return purpose;
    }

    private String node(String suffix, CrossNodeStatus status) {
        String nodeId = suffix + "-" + Long.toHexString(System.nanoTime());
        nodeIds.add(nodeId);
        nodes.registerOrHeartbeat(new CrossNodeInfo(nodeId, CrossNodeRole.PRIMARY, status, Set.of("default"),
                Set.of("any"), 1, "127.0.0.1", 9100, 1L), NOW);
        return nodeId;
    }

    /** 发布一份只有第 0 组、指定 owner 与代次的方案（租约的「被指派者」来源）。 */
    private void publish(String purpose, String ownerNodeId, long ownerEpoch) {
        placements.append(purpose, plan(purpose, SNAPSHOT, 1L,
                List.of(group(0, ownerNodeId, ownerEpoch)), placements.latest(purpose, SNAPSHOT).orElse(null)),
                0L, "it-tester", true);
    }

    private LeaseGrant acquire(String purpose, String nodeId) {
        return leases.acquireOrRenew(nodeId, 1L, List.of(new ShardKey(purpose, SNAPSHOT, 0)), NOW, TTL).get(0);
    }

    @Test
    public void holderAfterHandoffShouldStillRenewEvenIfPlanStillNamesTheOldOwner() {
        String purpose = newPurpose("lease_after_handoff");
        String first = node("first", CrossNodeStatus.UP);
        String second = node("second", CrossNodeStatus.UP);
        // 方案把这一组指派给 first；租约经交接落到 second（代次 +1），而方案没有重发。
        publish(purpose, first, 1L);
        acquire(purpose, first);
        ShardKey key = new ShardKey(purpose, SNAPSHOT, 0);
        publish(purpose, second, 2L);
        leases.reassign(key, 1L, second, NOW, TTL, true).orElseThrow();

        LeaseGrant renewed = leases.acquireOrRenew(second, 1L, List.of(key), NOW + 1L, TTL).get(0);

        assertTrue("交接来的持有者必须能续租（否则新主接手后立刻被 Fence、切主等于没做），实际："
                + renewed.reason(), renewed.granted());
        assertEquals(2L, renewed.lease().ownerEpoch());
        assertEquals(NOW + 1L + TTL, renewed.lease().leaseExpireAtMs());

        // 反向：原主（方案里仍写着它）不许借此把租约抢回去。
        LeaseGrant stolen = leases.acquireOrRenew(first, 1L, List.of(key), NOW + 2L, TTL).get(0);
        assertFalse("原主不能因为方案还写着自己就抢回来", stolen.granted());
    }

    @Test
    public void acquireShouldCreateActiveLeaseFromPlannedEpoch() {
        String purpose = newPurpose("lease_create");
        String owner = node("owner", CrossNodeStatus.UP);
        publish(purpose, owner, 1L);

        LeaseGrant grant = acquire(purpose, owner);

        assertTrue("被指派的 UP 节点必须拿到租约，实际：" + grant.reason(), grant.granted());
        assertEquals(LeaseState.ACTIVE, grant.lease().state());
        assertEquals(1L, grant.lease().ownerEpoch());
        assertEquals(NOW + TTL, grant.lease().leaseExpireAtMs());
    }

    @Test
    public void renewShouldExtendExpiryAndKeepEpoch() {
        String purpose = newPurpose("lease_renew");
        String owner = node("owner", CrossNodeStatus.UP);
        publish(purpose, owner, 3L);
        acquire(purpose, owner);

        LeaseGrant renewed = leases.acquireOrRenew(owner, 1L, List.of(new ShardKey(purpose, SNAPSHOT, 0)),
                NOW + TTL / 2, TTL).get(0);

        assertTrue(renewed.granted());
        assertEquals("续租不许改代次：改了会让正在跑的原主自己变成旧主", 3L, renewed.lease().ownerEpoch());
        assertEquals(NOW + TTL / 2 + TTL, renewed.lease().leaseExpireAtMs());
    }

    @Test
    public void unknownOrDownNodeShouldBeFenced() {
        String purpose = newPurpose("lease_unknown");
        String down = node("down", CrossNodeStatus.DOWN);
        publish(purpose, down, 1L);

        LeaseGrant grant = acquire(purpose, down);

        assertFalse(grant.granted());
        assertEquals(LeaseDirective.FENCE, grant.directive());
        assertTrue("原因要说清是状态问题，实际：" + grant.reason(), grant.reason().contains("未注册或状态不是 UP"));
    }

    @Test
    public void nodeThatIsNotThePlannedOwnerShouldBeRejected() {
        String purpose = newPurpose("lease_other");
        String owner = node("owner", CrossNodeStatus.UP);
        String other = node("other", CrossNodeStatus.UP);
        publish(purpose, owner, 1L);

        LeaseGrant grant = acquire(purpose, other);

        assertFalse("只有被指派的节点能拿租约", grant.granted());
        assertTrue("原因要指名真正的主，实际：" + grant.reason(), grant.reason().contains(owner));
    }

    @Test
    public void expiredLeaseShouldBeTakenOverWithHigherEpoch() {
        String purpose = newPurpose("lease_takeover");
        String first = node("first", CrossNodeStatus.UP);
        String second = node("second", CrossNodeStatus.UP);
        publish(purpose, first, 1L);
        acquire(purpose, first);
        // 控制面把组改到第二个节点（等价于故障后重排 + 原主失联）。
        placements.append(purpose, plan(purpose, SNAPSHOT, 2L, List.of(group(0, second, 2L)),
                placements.latest(purpose, SNAPSHOT).orElse(null)), 1L, "it-tester", true);

        LeaseGrant live = acquire(purpose, second);
        assertFalse("原主租约还没过期时不许抢", live.granted());

        LeaseGrant taken = leases.acquireOrRenew(second, 1L, List.of(new ShardKey(purpose, SNAPSHOT, 0)),
                NOW + TTL + 1, TTL).get(0);

        assertTrue("原主过期后必须能接管，实际：" + taken.reason(), taken.granted());
        assertEquals(second, taken.lease().ownerNodeId());
        assertTrue("接管必须推进代次（旧主的迟到写要被拒）", taken.lease().ownerEpoch() > 1L);
    }

    @Test
    public void migratingThenHandoffShouldMoveOwnershipAndBumpEpoch() {
        String purpose = newPurpose("lease_handoff");
        String first = node("first", CrossNodeStatus.UP);
        String second = node("second", CrossNodeStatus.UP);
        publish(purpose, first, 1L);
        acquire(purpose, first);
        ShardKey key = new ShardKey(purpose, SNAPSHOT, 0);

        assertTrue("MIGRATING 必须按代次做乐观锁", leases.markMigrating(key, 1L, second, NOW));
        assertFalse("代次不匹配时不许置 MIGRATING", leases.markMigrating(key, 99L, second, NOW));

        LeaseGrant draining = acquire(purpose, first);
        assertFalse("原主在交接期不许继续续租", draining.granted());
        assertEquals(LeaseDirective.DRAIN, draining.directive());

        assertEquals(Optional.empty(), leases.completeHandoff(key, 99L, NOW, TTL, ""));
        ShardLease handedOff = leases.completeHandoff(key, 1L, NOW, TTL, "").orElseThrow();
        assertEquals(second, handedOff.ownerNodeId());
        assertEquals(2L, handedOff.ownerEpoch());
        assertEquals(LeaseState.ACTIVE, handedOff.state());
        assertEquals("", handedOff.targetNodeId());
    }

    @Test
    public void reassignShouldRequireExpiryOrMigratingUnlessForced() {
        String purpose = newPurpose("lease_reassign");
        String owner = node("owner", CrossNodeStatus.UP);
        String target = node("target", CrossNodeStatus.UP);
        publish(purpose, owner, 1L);
        acquire(purpose, owner);
        ShardKey key = new ShardKey(purpose, SNAPSHOT, 0);

        assertEquals("未过期且非 MIGRATING 时不许改主", Optional.empty(), leases.reassign(key, 1L, target, NOW, TTL,
                false));
        assertEquals("代次不匹配一律返回空", Optional.empty(), leases.reassign(key, 5L, target, NOW, TTL, true));
        ShardLease forced = leases.reassign(key, 1L, target, NOW, TTL, true).orElseThrow();
        assertEquals(target, forced.ownerNodeId());
        assertEquals(2L, forced.ownerEpoch());
    }

    @Test
    public void alignWithPlacementShouldNeverLowerEpochAndSkipMigrating() {
        String purpose = newPurpose("lease_align");
        String first = node("first", CrossNodeStatus.UP);
        String second = node("second", CrossNodeStatus.UP);
        leases.alignWithPlacement(purpose, SNAPSHOT, List.of(group(0, first, 5L)), NOW, TTL);

        // 用旧方案重发（代次 2 < 库里 5）：必须保留 5，否则栅栏令牌被退回去。
        leases.alignWithPlacement(purpose, SNAPSHOT, List.of(group(0, first, 2L)), NOW, TTL);
        assertEquals(5L, leases.leasesOf(first).get(0).ownerEpoch());

        // 交接中的组不碰：把 MIGRATING 打成 ACTIVE 等于中断交接。
        leases.markMigrating(new ShardKey(purpose, SNAPSHOT, 0), 5L, second, NOW);
        leases.alignWithPlacement(purpose, SNAPSHOT, List.of(group(0, first, 9L)), NOW, TTL);
        ShardLease still = leases.leasesOf(first).get(0);
        assertEquals(LeaseState.MIGRATING, still.state());
        assertEquals(5L, still.ownerEpoch());
    }

    @Test
    public void expiredActiveShouldListPastDueLeasesOnly() {
        String purpose = newPurpose("lease_expired");
        String owner = node("owner", CrossNodeStatus.UP);
        publish(purpose, owner, 1L);
        acquire(purpose, owner);

        assertTrue("还没到期不该出现在巡检结果里",
                leases.expiredActive(NOW + TTL - 1, 0L, 100).stream()
                        .noneMatch(lease -> lease.purpose().equals(purpose)));
        assertTrue("到期后必须能被巡检捞到",
                leases.expiredActive(NOW + TTL + 1, 0L, 100).stream()
                        .anyMatch(lease -> lease.purpose().equals(purpose)));
    }
}
