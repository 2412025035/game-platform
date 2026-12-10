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

import javax.sql.DataSource;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.misc.warzone.placement.GroupPlacement;
import com.zyd.game.misc.warzone.placement.PlacementPlan;
import com.zyd.game.misc.warzone.placement.PlacementPublishResult;
import com.zyd.game.misc.warzone.placement.PlacementSnapshot;
import com.zyd.game.misc.warzone.placement.ShardKey;

/**
 * <b>承载方案的真实库契约</b>（{@code cross_placement_*} 四张表）。
 *
 * <p>缺省跳过：需要 {@code -Dwarzone.db.properties}（回退 {@code -Dplatform.db.properties}），
 * 见 {@link TestDatabases}。本模块 pom 不带 JDBC 驱动（GPL），驱动由部署方提供。
 *
 * <p><b>它钉住四条契约</b>（都不是 SQL 语法问题）：
 * <ol>
 *   <li>版本号由存储分配：并发重试不会拿到同一个 {@code PlacementVersion} 写两份不同内容；</li>
 *   <li><b>先判幂等、再判乐观锁</b>：应答丢失后的重试（同策略版本 + 同摘要）必须返回已有版本，
 *       而不是报冲突 —— 否则调用方会一直重试，或者误以为需要人工介入；</li>
 *   <li>旧版本必须仍然按版本号可读：期内共存的多期版本靠它回溯；</li>
 *   <li><b>期内搬组守卫</b>：目标组还在别的节点上跑（租约未过期）时禁止直接发布，
 *       必须走 switchover 或显式 {@code force}（否则两个进程会同时写同一组）。</li>
 * </ol>
 */
public class JdbcPlacementStoreTest {

    private static final long SNAPSHOT = 7L;

    private static DataSource dataSource;

    private final List<String> purposes = new ArrayList<>();

    private JdbcPlacementStore store;

    private JdbcShardLeaseStore leaseStore;

    @BeforeClass
    public static void openDatabase() {
        dataSource = TestDatabases.platform();
    }

    @Before
    public void createStore() {
        store = new JdbcPlacementStore(dataSource, () -> NOW);
        leaseStore = new JdbcShardLeaseStore(dataSource);
    }

    @After
    public void cleanUp() throws SQLException {
        for (String purpose : purposes) {
            PlacementDbFixtures.cleanUp(dataSource, purpose);
        }
        purposes.clear();
    }

    private String newPurpose(String prefix) {
        String purpose = uniquePurpose(prefix);
        purposes.add(purpose);
        return purpose;
    }

    private PlacementPublishResult append(String purpose, List<GroupPlacement> groups, long expectedRevision,
                                          boolean force) {
        PlacementPlan next = plan(purpose, SNAPSHOT, 1L, groups, store.latest(purpose, SNAPSHOT).orElse(null));
        return store.append(purpose, next, expectedRevision, "it-tester", force);
    }

    @Test
    public void appendShouldAllocateFirstVersionAndReadItBack() {
        String purpose = newPurpose("place_first");

        PlacementPublishResult result = append(purpose, List.of(group(0, "cross-1", 1L)), 0L, false);

        assertTrue("首版必须发布成功，实际：" + result.reason(), result.published());
        assertEquals(1L, result.placementVersion());
        assertEquals(1L, result.revision());
        assertEquals(1L, store.currentRevision(purpose, SNAPSHOT));

        PlacementSnapshot latest = store.latest(purpose, SNAPSHOT).orElseThrow();
        assertEquals(1L, latest.placementVersion());
        assertEquals(SNAPSHOT, latest.snapshotVersion());
        assertEquals("cross-1", latest.placements().get(0).ownerNodeId());
        assertEquals(1L, latest.placements().get(0).ownerEpoch());
        assertTrue("读回的方案摘要必须自洽", latest.digestMatches());
        assertEquals(latest.digest(), store.byVersion(purpose, SNAPSHOT, 1L).orElseThrow().digest());
    }

    @Test
    public void retryWithSameContentShouldBeIdempotentEvenWithStaleRevision() {
        String purpose = newPurpose("place_idem");
        append(purpose, List.of(group(0, "cross-1", 1L)), 0L, false);

        // 应答丢失后的重试：内容不变，但调用方手里的修订号还是 0。
        PlacementPublishResult retry = append(purpose, List.of(group(0, "cross-1", 1L)), 0L, false);

        assertFalse("重试不该再产生一个版本", retry.published());
        assertTrue("必须是幂等命中而不是冲突，实际：" + retry.reason(), retry.reason().contains("内容与当前版本相同"));
        assertEquals(1L, retry.placementVersion());
        assertEquals(1L, store.currentRevision(purpose, SNAPSHOT));
    }

    @Test
    public void differentContentWithStaleRevisionShouldConflict() {
        String purpose = newPurpose("place_conflict");
        append(purpose, List.of(group(0, "cross-1", 1L)), 0L, false);

        PlacementPublishResult changed = append(purpose, List.of(group(0, "cross-2", 2L)), 0L, true);

        assertFalse(changed.published());
        assertEquals(1L, changed.revision());
        assertEquals(0L, changed.placementVersion());
        assertTrue("冲突原因必须指名期望值与当前值，实际：" + changed.reason(),
                changed.reason().contains("期望 0") && changed.reason().contains("当前 1"));
        assertEquals("冲突不允许落任何行", 1L, store.latest(purpose, SNAPSHOT).orElseThrow().placementVersion());
    }

    @Test
    public void republishShouldIncrementVersionAndKeepOldVersionReadable() {
        String purpose = newPurpose("place_versions");
        append(purpose, List.of(group(0, "cross-1", 1L)), 0L, false);
        PlacementPublishResult second = append(purpose, List.of(group(0, "cross-2", 2L)), 1L, true);

        assertTrue(second.published());
        assertEquals(2L, second.placementVersion());
        assertEquals(2L, store.currentRevision(purpose, SNAPSHOT));
        assertEquals("cross-2", store.latest(purpose, SNAPSHOT).orElseThrow().placements().get(0).ownerNodeId());
        assertEquals("旧版本必须仍按版本号可读", "cross-1",
                store.byVersion(purpose, SNAPSHOT, 1L).orElseThrow().placements().get(0).ownerNodeId());
    }

    @Test
    public void liveLeaseOnAnotherNodeShouldBlockMovingTheGroupUnlessForced() {
        String purpose = newPurpose("place_guard");
        append(purpose, List.of(group(0, "cross-1", 1L)), 0L, false);
        // 造一条 cross-1 上未过期的 ACTIVE 租约：等价于「这个组正在 cross-1 上跑」。
        leaseStore.alignWithPlacement(purpose, SNAPSHOT, List.of(group(0, "cross-1", 1L)), NOW, TTL);

        PlacementPublishResult blocked = append(purpose, List.of(group(0, "cross-2", 2L)), 1L, false);

        assertFalse("活租约还在原主上时不许直接搬组", blocked.published());
        assertTrue("拒绝原因要能指导动作（先 switchover 或显式 force），实际：" + blocked.reason(),
                blocked.reason().contains("期内搬组") && blocked.reason().contains("switchover"));

        PlacementPublishResult forced = append(purpose, List.of(group(0, "cross-2", 2L)), 1L, true);
        assertTrue("显式 force 必须放行，实际：" + forced.reason(), forced.published());
    }

    @Test
    public void alignWithPlacementCreatesLeaseForEveryPlannedGroup() {
        String purpose = newPurpose("place_align");
        append(purpose, List.of(group(0, "cross-1", 1L), group(1, "cross-2", 1L)), 0L, false);

        leaseStore.alignWithPlacement(purpose, SNAPSHOT,
                List.of(group(0, "cross-1", 1L), group(1, "cross-2", 1L)), NOW, TTL);

        assertEquals(1, leaseStore.leasesOf("cross-1").size());
        assertEquals(1, leaseStore.leasesOf("cross-2").size());
        assertEquals(NOW + TTL, leaseStore.leasesOf("cross-1").get(0).leaseExpireAtMs());
        assertEquals(new ShardKey(purpose, SNAPSHOT, 1), new ShardKey(purpose, SNAPSHOT,
                leaseStore.leasesOf("cross-2").get(0).groupIndex()));
    }
}
