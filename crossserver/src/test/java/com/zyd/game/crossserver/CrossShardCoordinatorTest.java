package com.zyd.game.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.Test;

import com.zyd.game.base.util.LogSink;
import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.CrossNodeRole;
import com.zyd.game.misc.warzone.placement.CrossNodeStatus;
import com.zyd.game.misc.warzone.placement.LeaseDirective;
import com.zyd.game.misc.warzone.placement.LeaseGrant;
import com.zyd.game.misc.warzone.placement.LeaseState;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;

/**
 * 心跳与租约巡检：授予、交接、自裁、断线后的自愈。
 */
public class CrossShardCoordinatorTest {

    private static final String NODE = "cross-1";

    private static final String PURPOSE = "activity_a";

    private static final ShardKey KEY = new ShardKey(PURPOSE, 1L, 0);

    /** 控制面替身。 */
    static final class FakeControl implements CrossShardCoordinator.ControlPort {

        CrossNodeInfo confirmed = new CrossNodeInfo(NODE, CrossNodeRole.PRIMARY, CrossNodeStatus.UP,
                Set.of("default"), Set.of(PURPOSE), 1, "10.0.0.1", 9101, 5L);

        List<LeaseGrant> grants = List.of();

        List<CrossShardCoordinator.ShardAssignment> assignments = List.of();

        boolean failRenew;

        int renewCalls;

        List<CrossNodeInfo> directory = List.of();

        @Override
        public CrossNodeInfo register(CrossNodeInfo self) {
            return confirmed;
        }

        @Override
        public List<LeaseGrant> renew(String nodeId, long generation, List<ShardKey> shards, long nowMs) {
            renewCalls++;
            if (failRenew) {
                throw new IllegalStateException("控制面暂时不可达");
            }
            return grants;
        }

        @Override
        public List<CrossShardCoordinator.ShardAssignment> assignmentsOf(String nodeId) {
            return assignments;
        }

        @Override
        public Optional<Long> reportFlushed(ShardKey key, long ownerEpoch, String stateDigest) {
            return Optional.of(ownerEpoch + 1);
        }

        @Override
        public Optional<String> revertHandoff(ShardKey key, long ownerEpoch, String nodeId, String reason) {
            // 本用例不触发对账失败；返回「控制面接受回退」的形态，避免把未覆盖路径伪装成拒绝
            return Optional.of(nodeId);
        }

        @Override
        public List<CrossNodeInfo> nodeDirectory() {
            return directory;
        }
    }

    /** 记录回调的监听器。 */
    static final class RecordingListener implements CrossShardCoordinator.Listener {

        final List<ShardLease> granted = new ArrayList<>();

        final List<ShardLease> drained = new ArrayList<>();

        final List<ShardLease> fenced = new ArrayList<>();

        int localFenced;

        @Override
        public void onGranted(ShardLease lease) {
            granted.add(lease);
        }

        @Override
        public void onDrain(ShardLease lease) {
            drained.add(lease);
        }

        @Override
        public void onFence(ShardLease lease) {
            fenced.add(lease);
        }

        @Override
        public void onLocallyFenced() {
            localFenced++;
        }
    }

    private static final LogSink NOOP_LOG = (level, event, fields) -> {
    };

    private static ShardLease lease(String owner, long epoch, long expireAt) {
        return new ShardLease(PURPOSE, 1L, 0, owner, epoch, LeaseState.ACTIVE, "", expireAt);
    }

    /** 让控制面在下一轮里把这个组派给本节点（`tick` 通过 assignmentsOf 发现新分片）。 */
    private static void assign(FakeControl control, long epoch) {
        control.assignments = List.of(new CrossShardCoordinator.ShardAssignment(
                lease(NODE, epoch, 40_000L), List.of(1, 2, 3)));
    }

    @Test
    public void bootstrapShouldLoadAssignmentsAndConfirmGeneration() {
        FakeControl control = new FakeControl();
        control.assignments = List.of(new CrossShardCoordinator.ShardAssignment(lease(NODE, 2L, 100L),
                List.of(1, 2, 3)));
        LeaseRegistry leases = new LeaseRegistry(15_000L, 0L);
        RecordingListener listener = new RecordingListener();
        CrossShardCoordinator coordinator = new CrossShardCoordinator(NODE, 2_000L, control, leases, listener,
                NOOP_LOG, () -> 0L);

        coordinator.bootstrap(new CrossNodeInfo(NODE, CrossNodeRole.PRIMARY, CrossNodeStatus.UP,
                Set.of("default"), Set.of(PURPOSE), 1, "10.0.0.1", 9101, 1L));

        assertEquals("代次必须采用控制面确认值", 5L, coordinator.generation());
        assertEquals(1, listener.granted.size());
        assertTrue(leases.serves(KEY));
        assertEquals(List.of(1, 2, 3), coordinator.zoneIdsOf(KEY));
    }

    @Test
    public void grantedRenewShouldKeepServing() {
        FakeControl control = new FakeControl();
        control.grants = List.of(LeaseGrant.granted(lease(NODE, 3L, 20_000L)));
        LeaseRegistry leases = new LeaseRegistry(15_000L, 0L);
        RecordingListener listener = new RecordingListener();
        CrossShardCoordinator coordinator = new CrossShardCoordinator(NODE, 2_000L, control, leases, listener,
                NOOP_LOG, () -> 0L);
        coordinator.bootstrap(self());
        assign(control, 3L);

        coordinator.tick(5_000L);

        assertEquals(1, control.renewCalls);
        assertTrue("装载与续租至少各触发一次 granted：" + listener.granted, listener.granted.size() >= 1);
        assertTrue(leases.serves(KEY));
        assertEquals(3L, leases.epochOf(KEY));
    }

    @Test
    public void drainDirectiveShouldTriggerFlushPath() {
        FakeControl control = new FakeControl();
        // 真实的 DRAIN 结论里租约是 MIGRATING（原主仍在，但不再算「接客」）。
        control.grants = List.of(new LeaseGrant(
                new ShardLease(PURPOSE, 1L, 0, NODE, 3L, LeaseState.MIGRATING, "cross-2", 20_000L),
                false, LeaseDirective.DRAIN, "正在交接"));
        LeaseRegistry leases = new LeaseRegistry(15_000L, 0L);
        RecordingListener listener = new RecordingListener();
        CrossShardCoordinator coordinator = new CrossShardCoordinator(NODE, 2_000L, control, leases, listener,
                NOOP_LOG, () -> 0L);
        coordinator.bootstrap(self());
        assign(control, 3L);

        coordinator.tick(5_000L);

        assertTrue("交接必须走 DRAIN 回调：" + listener.drained, listener.drained.size() >= 1);
        assertFalse("交接中不再接新请求", leases.serves(KEY));
    }

    @Test
    public void fenceDirectiveShouldStopServingWithoutFlush() {
        FakeControl control = new FakeControl();
        control.grants = List.of(new LeaseGrant(lease("cross-2", 4L, 20_000L), false, LeaseDirective.FENCE,
                "代次已被推进"));
        LeaseRegistry leases = new LeaseRegistry(15_000L, 0L);
        RecordingListener listener = new RecordingListener();
        CrossShardCoordinator coordinator = new CrossShardCoordinator(NODE, 2_000L, control, leases, listener,
                NOOP_LOG, () -> 0L);
        coordinator.bootstrap(self());
        assign(control, 3L);

        coordinator.tick(5_000L);

        assertTrue("失联必须走 FENCE 回调：" + listener.fenced, listener.fenced.size() >= 1);
        assertFalse(leases.serves(KEY));
    }

    @Test
    public void staleLeaseShouldFenceLocallyButKeepRenewing() {
        FakeControl control = new FakeControl();
        control.grants = List.of(LeaseGrant.granted(lease(NODE, 3L, 40_000L)));
        LeaseRegistry leases = new LeaseRegistry(15_000L, 0L);
        RecordingListener listener = new RecordingListener();
        CrossShardCoordinator coordinator = new CrossShardCoordinator(NODE, 2_000L, control, leases, listener,
                NOOP_LOG, () -> 0L);
        coordinator.bootstrap(self());
        assign(control, 3L);

        // 先在 t=0 拿到这一组（续租成功即续租时钟归零），再让时间跳过「TTL - 提前量」。
        assertEquals(1, coordinator.tick(0L));
        assertEquals("刚续上就自裁说明时钟没被推进", 0, listener.localFenced);

        // TTL 15s，提前量 2s：距上次成功续租 13s 即应自裁。
        coordinator.tick(13_000L);

        assertEquals("先自裁，再续租：自裁不能变成永久下线", 1, listener.localFenced);
        assertTrue("这一次续租成功，服务应恢复", leases.serves(KEY));
        assertEquals(3L, leases.epochOf(KEY));
    }

    @Test
    public void renewFailureShouldNotRefreshLeaseClock() {
        FakeControl control = new FakeControl();
        control.grants = List.of(LeaseGrant.granted(lease(NODE, 3L, 40_000L)));
        LeaseRegistry leases = new LeaseRegistry(15_000L, 0L);
        RecordingListener listener = new RecordingListener();
        CrossShardCoordinator coordinator = new CrossShardCoordinator(NODE, 2_000L, control, leases, listener,
                NOOP_LOG, () -> 0L);
        coordinator.bootstrap(self());
        assign(control, 3L);

        assertEquals("先成功续租一次（时钟 = 0）", 1, coordinator.tick(0L));

        control.failRenew = true;
        assertEquals(0, coordinator.tick(3_000L));
        assertTrue("失败不能刷新租约时钟：到点必须自裁",
                leases.leaseStaleLocally(13_000L, 2_000L));
    }

    @Test
    public void emptyRegistryShouldNeverBeStaleLocally() {
        // 手里一组都没有时没有可保护的对象；而本地自裁会把已 UNLOADED 的槽也一并忘掉，
        // 交接完成后旧主正是这个处境：忘掉槽就把 NOT_OWNER（调用方会刷新路由）退化成
        // VERSION_MISMATCH（调用方只会一直打到本进程）。
        LeaseRegistry leases = new LeaseRegistry(15_000L, 0L);
        assertFalse("空租约表不该被判过期", leases.leaseStaleLocally(1_000_000L, 2_000L));
    }

    @Test
    public void leaseGrantedBetweenTicksShouldNotBeFencedByStaleClock() {
        FakeControl control = new FakeControl();
        LeaseRegistry leases = new LeaseRegistry(15_000L, 0L);
        RecordingListener listener = new RecordingListener();
        CrossShardCoordinator coordinator = new CrossShardCoordinator(NODE, 2_000L, control, leases, listener,
                NOOP_LOG, () -> 0L);
        coordinator.bootstrap(self());

        // 一组都没有的两轮心跳（心跳也是一次成功的控制面往返，必须推进续租时钟）。
        coordinator.tick(0L);
        coordinator.tick(10_000L);
        // 装载路径自己刷了一次指派：这一组是在两次 tick 之间进本地视图的。
        assign(control, 3L);
        coordinator.zoneIdsOf(KEY);
        control.grants = List.of(LeaseGrant.granted(lease(NODE, 3L, 40_000L)));

        coordinator.tick(14_000L);

        assertEquals("两次心跳之间进来的组不能按「很久没续租」立刻自裁", 0, listener.localFenced);
        assertTrue(leases.serves(KEY));
    }

    @Test
    public void newlyAssignedShardShouldBeDiscoveredBeforeWatchdogCanFailItBack() {
        // TTL 15s + 宽限 10s：看门狗在 25s 后就会把没人续的组判过期。
        // 交接目标只能靠 assignmentsOf 发现自己拿了新组，若刷新间隔固定 30s，新组会在装载前被切走。
        FakeControl control = new FakeControl();
        control.assignments = List.of(new CrossShardCoordinator.ShardAssignment(lease(NODE, 1L, 40_000L),
                List.of(1, 2, 3)));
        LeaseRegistry leases = new LeaseRegistry(15_000L, 0L);
        RecordingListener listener = new RecordingListener();
        CrossShardCoordinator coordinator = new CrossShardCoordinator(NODE, 2_000L, control, leases, listener,
                NOOP_LOG, () -> 0L);
        coordinator.bootstrap(self());
        coordinator.tick(0L);

        ShardKey handedOff = new ShardKey(PURPOSE, 1L, 1);
        ShardLease handedOffLease = new ShardLease(PURPOSE, 1L, 1, NODE, 2L, LeaseState.ACTIVE, "", 40_000L);
        control.assignments = List.of(
                new CrossShardCoordinator.ShardAssignment(lease(NODE, 1L, 40_000L), List.of(1, 2, 3)),
                new CrossShardCoordinator.ShardAssignment(handedOffLease, List.of(4, 5)));

        // TTL 的一半（7.5s）后必须已发现，远早于看门狗的 25s 窗口。
        coordinator.tick(8_000L);

        assertTrue("8s 内必须发现新指派：" + listener.granted, listener.granted.stream()
                .anyMatch(lease -> lease.groupIndex() == 1));
        assertTrue(leases.serves(handedOff));
        assertEquals(List.of(4, 5), coordinator.zoneIdsOf(handedOff));
    }

    private static CrossNodeInfo self() {
        return new CrossNodeInfo(NODE, CrossNodeRole.PRIMARY, CrossNodeStatus.UP, Set.of("default"),
                Set.of(PURPOSE), 1, "10.0.0.1", 9101, 1L);
    }

    @Test
    public void bootstrapShouldPassWhenRegisteredAddressMatches() {
        FakeControl control = new FakeControl();
        control.directory = List.of(new CrossNodeInfo(NODE, CrossNodeRole.PRIMARY, CrossNodeStatus.UP,
                Set.of("default"), Set.of(PURPOSE), 1, "10.0.0.1", 9101, 5L));
        CrossShardCoordinator coordinator = new CrossShardCoordinator(NODE, 2_000L, control,
                new LeaseRegistry(15_000L, 0L), new RecordingListener(), NOOP_LOG, () -> 0L);

        coordinator.bootstrap(self());

        assertEquals(5L, coordinator.generation());
    }

    @Test
    public void bootstrapShouldFailLoudlyWhenRegisteredHostDiffers() {
        FakeControl control = new FakeControl();
        control.directory = List.of(new CrossNodeInfo(NODE, CrossNodeRole.PRIMARY, CrossNodeStatus.UP,
                Set.of("default"), Set.of(PURPOSE), 1, "10.0.0.9", 9101, 5L));
        CrossShardCoordinator coordinator = new CrossShardCoordinator(NODE, 2_000L, control,
                new LeaseRegistry(15_000L, 0L), new RecordingListener(), NOOP_LOG, () -> 0L);

        IllegalStateException error = assertThrows(IllegalStateException.class, () -> coordinator.bootstrap(self()));

        assertTrue(error.getMessage().contains("10.0.0.9"));
    }

    @Test
    public void bootstrapShouldFailLoudlyWhenRegisteredPortDiffers() {
        FakeControl control = new FakeControl();
        control.directory = List.of(new CrossNodeInfo(NODE, CrossNodeRole.PRIMARY, CrossNodeStatus.UP,
                Set.of("default"), Set.of(PURPOSE), 1, "10.0.0.1", 9202, 5L));
        CrossShardCoordinator coordinator = new CrossShardCoordinator(NODE, 2_000L, control,
                new LeaseRegistry(15_000L, 0L), new RecordingListener(), NOOP_LOG, () -> 0L);

        assertThrows(IllegalStateException.class, () -> coordinator.bootstrap(self()));
    }

    @Test
    public void bootstrapShouldIgnoreOtherNodesInDirectory() {
        FakeControl control = new FakeControl();
        control.directory = List.of(new CrossNodeInfo("cross-2", CrossNodeRole.PRIMARY, CrossNodeStatus.UP,
                Set.of("default"), Set.of(PURPOSE), 1, "10.0.0.9", 9999, 5L));
        CrossShardCoordinator coordinator = new CrossShardCoordinator(NODE, 2_000L, control,
                new LeaseRegistry(15_000L, 0L), new RecordingListener(), NOOP_LOG, () -> 0L);

        coordinator.bootstrap(self());

        assertEquals(5L, coordinator.generation());
    }
}