package com.zyd.game.rpc.warzone.publish;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Optional;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.misc.warzone.placement.CrossNodeRole;
import com.zyd.game.misc.warzone.placement.GroupPlacement;
import com.zyd.game.misc.warzone.placement.LeaseState;
import com.zyd.game.misc.warzone.placement.PlacementPlan;
import com.zyd.game.misc.warzone.placement.PlacementSnapshot;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.warzone.PlacementControlClient;
import com.zyd.game.rpc.warzone.PlacementControlService;

/**
 * 切主之后<b>承载方案必须跟着改主</b>的守卫用例。
 *
 * <p><b>为什么这条不能用「租约对了」当判据</b>：游戏服的路由表读的是方案
 * （{@code OwnerNodeId + OwnerEpoch}），不是租约。只把租约改到新主、方案仍写着旧主时，
 * 游戏服会一直把请求打给旧主（旧主回 {@code NOT_OWNER}），刷新后读到的还是旧方案 ——
 * 现象是「切主成功，但流量永远回不来」。真缺陷就是这么被四进程用例挖出来的。
 *
 * <p>敏感性：把控制服务里的 {@code republishFailure} 去掉 → 下面两条都会红
 * （读回的方案仍指向 {@code cross-1} / 代次仍是 1）。
 */
public class PlacementControlHandoffRepublishTest {

    private static final String PURPOSE = "activity_a";

    private static final long TTL = 15_000L;

    private static final ShardKey KEY_0 = new ShardKey(PURPOSE, 1L, 0);

    private PlacementTestSupport.RecordingRepo repo;

    private PlacementTestSupport.MemLeaseStore leases;

    private PlacementTestSupport.MemNodeStore nodes;

    private PlacementTestSupport.MemPolicyStore policies;

    private PlacementPublisher publisher;

    private LeaseManager manager;

    private RpcServer server;

    private PlacementControlClient client;

    @Before
    public void startControlPlane() {
        leases = new PlacementTestSupport.MemLeaseStore();
        nodes = new PlacementTestSupport.MemNodeStore(
                PlacementTestSupport.node("cross-1", CrossNodeRole.PRIMARY, "default", PURPOSE),
                PlacementTestSupport.node("cross-2", CrossNodeRole.PRIMARY, "default", PURPOSE));
        policies = new PlacementTestSupport.MemPolicyStore(
                PlacementTestSupport.policy(PURPOSE, "default", "", 10));
        repo = new PlacementTestSupport.RecordingRepo();
        publisher = new PlacementPublisher(repo, repo, policies, nodes, leases, TTL);
        manager = new LeaseManager(leases, policies, nodes, TTL);

        PlacementPlan plan = publisher.preview(PlacementTestSupport.snapshot(PURPOSE, 20, 10));
        assertTrue("前置：方案必须发布成功", publisher.publish(plan, 0L, "gm#1", false).published());
        // 方案对齐不会替我们建租约（那是租约存储的事）：这里手工放一把「cross-1 是第 0 组的主」。
        leases.put(new ShardLease(PURPOSE, 1L, 0, "cross-1", 1L, LeaseState.ACTIVE, "", Long.MAX_VALUE));

        server = RpcServer.start(0, new PlacementControlService(repo, publisher, manager, nodes,
                () -> 1_000L).bind());
        client = PlacementControlClient.connect("127.0.0.1", server.port(), 5_000L);
    }

    @After
    public void stopControlPlane() {
        if (client != null) {
            client.close();
        }
        if (server != null) {
            server.close();
        }
    }

    @Test
    public void gracefulHandoffShouldRepublishPlacementToTheNewOwner() {
        assertTrue("切主第一步必须被接受",
                client.switchover(KEY_0, 1L, "cross-2", "gm#1", "计划内换机", false).accepted());

        Optional<Long> epoch = client.reportFlushed(KEY_0, 1L, "digest");

        assertTrue("刷库上报必须被接受", epoch.isPresent());
        assertEquals("交接后代次 +1", 2L, epoch.get().longValue());
        PlacementSnapshot latest = repo.latest(PURPOSE, 1L).orElseThrow();
        GroupPlacement moved = latest.placements().get(0);
        assertEquals("方案必须改成新主：游戏服按它转发，不改就等于没切", "cross-2", moved.ownerNodeId());
        assertEquals("方案的代次必须跟上租约", 2L, moved.ownerEpoch());
        assertEquals("未被点名的组必须原样保留", "cross-2", latest.placements().get(1).ownerNodeId());
        assertEquals("只改一组：另一组代次不动", 1L, latest.placements().get(1).ownerEpoch());
        assertTrue("重发后摘要必须自洽", latest.digestMatches());
    }

    @Test
    public void forcedSwitchoverShouldRepublishPlacementToTheNewOwner() {
        PlacementControlClient.SwitchoverResult forced = client.switchover(KEY_0, 1L, "cross-2", "gm#1", "应急强切", true);

        assertTrue("强切必须被接受", forced.accepted());
        assertEquals("强切不等刷库，代次直接 +1", 2L, forced.ownerEpoch());
        PlacementSnapshot latest = repo.latest(PURPOSE, 1L).orElseThrow();
        assertEquals("方案必须改成新主", "cross-2", latest.placements().get(0).ownerNodeId());
        assertEquals(2L, latest.placements().get(0).ownerEpoch());
    }
}