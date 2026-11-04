package com.zyd.game.misc.consumer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import java.util.Optional;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.misc.Fixtures;
import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZoneDiff;
import com.zyd.game.misc.warzone.WarZoneRef;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.publish.InMemoryWarZoneStore;
import com.zyd.game.misc.warzone.publish.PublishResult;
import com.zyd.game.misc.warzone.publish.SimpleWarZonePublicationService;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.misc.zone.ZoneStatus;

/**
 * 三类角色消费夹具的验收（任务书 §8.2）：<b>同一版本在三个消费者中得到相同的成员、
 * 反向索引和内容摘要</b>，且各自的「拿快照方式」差异被显式表达。
 *
 * <p>三条角色特有的行为各有一条用例守着，因为它们正是「同一版本给出不同答案」的来源：
 * 游戏服<b>不跟随新版本</b>（加载后只用本地那份）、跨服<b>拒绝错版本</b>、
 * GM 把「未发布」显示成状态而不是异常。
 */
public class ConsumerParityTest {

    private static final long T0 = 1_000L * Fixtures.DAY;
    private static final long BASIS = T0 + 10 * Fixtures.DAY;
    private static final long START_V2 = BASIS + Fixtures.DAY;
    private static final String PURPOSE = "ranking";

    private final InMemoryWarZoneStore store = new InMemoryWarZoneStore();
    private final SimpleWarZonePublicationService service = new SimpleWarZonePublicationService(store);

    private static ZoneDirectorySnapshot directory() {
        return Fixtures.directory(1L, T0,
                Fixtures.zone(1, T0, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, T0, ZoneStatus.OPEN, 2),
                Fixtures.zone(3, T0, ZoneStatus.OPEN, 3),
                Fixtures.zone(4, T0, ZoneStatus.OPEN, 4));
    }

    private PartitionPlan plan(String periodKey, List<List<Integer>> groups) {
        return service.preview(Fixtures.explicit(PURPOSE, periodKey, 1L, groups), directory(), BASIS);
    }

    /** v1: [[1,2],[3,4]]（zone3 在第 1 组）；v2: [[1,2,3],[4]]（zone3 在第 0 组），v2 从 START_V2 生效。 */
    @Before
    public void publishTwoVersions() {
        service.publish(PURPOSE, plan("p1", List.of(List.of(1, 2), List.of(3, 4))), BASIS, -1L, 0L);
        service.publish(PURPOSE, plan("p2", List.of(List.of(1, 2, 3), List.of(4))), START_V2, -1L, 1L);
    }

    // ------------------------------------------------------------------ 三消费者一致

    @Test
    public void threeConsumersShouldAgreeOnMembersAndDigest() {
        WarZoneSnapshot reference = store.versionFor(PURPOSE, 1L).orElseThrow();

        GameServerWarZoneView gameServer = new GameServerWarZoneView(PURPOSE, store);
        gameServer.load(BASIS);
        CrossServerWarZoneView crossServer = new CrossServerWarZoneView(store, PURPOSE, 1L);
        GmWarZoneConsole gm = new GmWarZoneConsole(PURPOSE, store, service);

        assertEquals(reference.digest(), gameServer.loadedDigest());
        assertEquals(reference.digest(), crossServer.digest());
        assertEquals(reference.digest(), gm.effectiveAt(BASIS).orElseThrow().digest());

        assertEquals(crossServer.members(), gameServer.snapshot().warZones().stream()
                .flatMap(zone -> zone.zoneIds().stream()).sorted().toList());
        for (int zoneId = 1; zoneId <= 4; zoneId++) {
            WarZoneRef expected = reference.warZoneOf(zoneId);
            assertEquals(expected, gameServer.warZoneOf(zoneId));
            assertEquals(expected, crossServer.route(zoneId).ref());
            assertEquals(expected, gm.effectiveAt(BASIS).orElseThrow().warZoneOf(zoneId));
        }
    }

    // ------------------------------------------------------------------ 游戏服：加载后不跟随

    @Test
    public void gameServerShouldNotFollowNewerVersionAfterLoad() {
        GameServerWarZoneView view = new GameServerWarZoneView(PURPOSE, store);
        view.load(BASIS);
        assertEquals(1L, view.loadedVersion());
        assertEquals(1, view.warZoneOf(3).groupIndex());

        // v2 已在 publishTwoVersions 里发布并从 START_V2 生效：视图不重算、不跟随。
        assertEquals("加载后不能跟随新版本（否则同一场活动里会出现两个版本）",
                1, view.warZoneOf(3).groupIndex());
        assertEquals(1L, view.loadedVersion());

        view.load(START_V2);
        assertEquals(2L, view.loadedVersion());
        assertEquals(0, view.warZoneOf(3).groupIndex());
    }

    @Test
    public void gameServerShouldRefuseToAnswerBeforeLoad() {
        GameServerWarZoneView view = new GameServerWarZoneView(PURPOSE, store);
        assertEquals(0L, view.loadedVersion());
        assertNull(view.loadedDigest());
        try {
            view.warZoneOf(1);
            fail("未加载时必须拒绝回答（「没加载」与「被排除」是两件事）");
        } catch (IllegalStateException expected) {
            assertTrue("消息要给出该怎么做，实际：" + expected.getMessage(),
                    expected.getMessage().contains("先调 load(atMs)"));
        }
    }

    // ------------------------------------------------------------------ 跨服：钉死版本并拒绝错版本

    @Test
    public void crossServerShouldPinVersionAndRejectMismatch() {
        CrossServerWarZoneView view = new CrossServerWarZoneView(store, PURPOSE, 1L);
        assertEquals(1L, view.snapshotVersion());
        assertEquals(1, view.route(3).ref().groupIndex());
        assertEquals(1L, view.route(3).snapshotVersion());
        assertEquals(List.of(1, 2, 3, 4), view.members());
        assertEquals(List.of(3, 4), view.membersOf(new WarZoneRef(PURPOSE, "p1", 1)));

        view.verifyVersion(1L);
        try {
            view.verifyVersion(2L);
            fail("错版本必须拒绝（自动跟随会让同一活动跨版本）");
        } catch (IllegalStateException expected) {
            assertTrue("消息要带两个版本号，实际：" + expected.getMessage(),
                    expected.getMessage().contains("消息带 2") && expected.getMessage().contains("钉死 1"));
        }
    }

    @Test
    public void crossServerShouldNotFallBackToLatestWhenVersionMissing() {
        try {
            new CrossServerWarZoneView(store, PURPOSE, 99L);
            fail("版本不存在时不能退化成「用最新版本」");
        } catch (IllegalStateException expected) {
            assertTrue("消息要说明为什么不能退化，实际：" + expected.getMessage(),
                    expected.getMessage().contains("不能退化成"));
        }
    }

    @Test
    public void crossServerShouldReportExcludedZoneAsNullRef() {
        ZoneDirectorySnapshot withClosed = Fixtures.directory(1L, T0,
                Fixtures.zone(1, T0, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, T0, ZoneStatus.CLOSED, 2));
        PartitionPlan onlyOne = service.preview(
                Fixtures.explicit(PURPOSE, "p3", 1L, List.of(List.of(1))), withClosed, BASIS);
        service.publish(PURPOSE, onlyOne, START_V2 + Fixtures.DAY, -1L, 2L);

        CrossServerWarZoneView view = new CrossServerWarZoneView(store, PURPOSE, 3L);
        assertNull("被排除的服没有归属是合法结果，调用方必须显式处理", view.route(2).ref());
        assertEquals(List.of(1), view.members());
    }

    // ------------------------------------------------------------------ GM：状态、历史、差异、人工发布

    @Test
    public void gmShouldShowNotPublishedAsEmptyInsteadOfThrowing() {
        GmWarZoneConsole empty = new GmWarZoneConsole("cross_event", store, service);
        assertEquals(Optional.empty(), empty.latest());
        assertEquals(Optional.empty(), empty.effectiveAt(BASIS));
        assertTrue(empty.history(BASIS, BASIS + Fixtures.DAY).isEmpty());
    }

    @Test
    public void gmShouldDistinguishFutureVersionFromEffectiveOne() {
        GmWarZoneConsole gm = new GmWarZoneConsole(PURPOSE, store, service);
        assertEquals("最新版本是未来才生效的那份", 2L, gm.latest().orElseThrow().snapshotVersion());
        assertEquals("现在生效的仍是 v1", 1L, gm.effectiveAt(BASIS).orElseThrow().snapshotVersion());
        assertEquals("到了 START_V2 就是 v2", 2L, gm.effectiveAt(START_V2).orElseThrow().snapshotVersion());
        assertEquals(2, gm.history(BASIS, START_V2 + Fixtures.DAY).size());
    }

    @Test
    public void gmShouldComputeDiffBetweenVersions() {
        GmWarZoneConsole gm = new GmWarZoneConsole(PURPOSE, store, service);
        WarZoneDiff diff = gm.diff(1L, 2L).orElseThrow();
        assertFalse(diff.empty());
        assertEquals(1, diff.moves().size());
        assertEquals(3, diff.moves().get(0).zoneId());
        assertEquals(Optional.empty(), gm.diff(1L, 99L));
    }

    @Test
    public void gmManualPublishShouldCarryOperatorAndDiff() {
        GmWarZoneConsole gm = new GmWarZoneConsole(PURPOSE, store, service);
        PartitionPlan proposed = plan("p3", List.of(List.of(1, 2), List.of(3), List.of(4)));
        GmWarZoneConsole.ManualPublish published = gm.publishManual("gm_ops#1234", proposed,
                START_V2 + Fixtures.DAY, -1L, 2L);

        assertTrue(published.result().published());
        assertEquals("gm_ops#1234", published.operator());
        assertFalse("人工发布也要给出差异（写进发布记录）", published.diff().empty());
        assertEquals(3L, published.result().snapshotVersion());
    }

    @Test
    public void gmManualPublishConflictShouldStillReturnDiffAndReason() {
        GmWarZoneConsole gm = new GmWarZoneConsole(PURPOSE, store, service);
        PartitionPlan proposed = plan("p3", List.of(List.of(1, 2), List.of(3), List.of(4)));
        GmWarZoneConsole.ManualPublish conflicted = gm.publishManual("gm_ops#1234", proposed,
                START_V2 + Fixtures.DAY, -1L, 0L);

        assertFalse(conflicted.result().published());
        assertEquals(2L, conflicted.result().revision());
        assertFalse("冲突时也要给出「本来要改什么」", conflicted.diff().empty());
    }

    @Test
    public void gmManualPublishShouldRejectBlankOperator() {
        GmWarZoneConsole gm = new GmWarZoneConsole(PURPOSE, store, service);
        try {
            gm.publishManual("  ", plan("p3", List.of(List.of(1, 2), List.of(3), List.of(4))),
                    START_V2 + Fixtures.DAY, -1L, 2L);
            fail("操作来源为空必须拒绝：发布记录要能回答「是谁改的」");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("操作来源不能为空"));
        }
    }

    @Test
    public void gmPreviewDiffShouldTreatFirstPublishAsAllAdded() {
        GmWarZoneConsole fresh = new GmWarZoneConsole("cross_event", store, service);
        PartitionPlan plan = service.preview(
                Fixtures.explicit("cross_event", "p1", 1L, List.of(List.of(1, 2), List.of(3, 4))), directory(),
                BASIS);
        WarZoneDiff diff = fresh.previewDiff(plan);
        assertEquals("从未发布过时整份划分都算新增", List.of(1, 2, 3, 4), diff.addedZones());
        assertTrue(diff.moves().isEmpty());
    }

    @Test
    public void publishResultShouldBeReadableForRecords() {
        GmWarZoneConsole gm = new GmWarZoneConsole(PURPOSE, store, service);
        PartitionPlan proposed = plan("p3", List.of(List.of(1, 2), List.of(3), List.of(4)));
        GmWarZoneConsole.ManualPublish published = gm.publishManual("gm_ops#1", proposed,
                START_V2 + Fixtures.DAY, -1L, 2L);
        PublishResult result = published.result();
        assertEquals(3L, result.revision());
        assertEquals("ok", result.reason());
    }
}