package com.zyd.game.gameserver.user;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

import org.junit.Test;

import com.zyd.game.gameserver.zone.Zone;
import com.zyd.game.gameserver.zone.ZoneResource;
import com.zyd.game.gameserver.zone.config.ZoneResourceConfig;

/**
 * {@link ZoneOpenDayScheduler} 的任务句柄管理（纯逻辑，不启调度器、不连库）。
 *
 * <h2>为什么值得单独测</h2>
 * 它每个合服单元起一条 60 秒周期的任务，任务持有单元引用。三条失败路径都不会报错，
 * 只会表现成「定时任务越积越多」或「单元回收不掉」：
 * <ul>
 *   <li>单元销毁时没 cancel → 任务继续跑，且一直持有已销毁的单元；</li>
 *   <li>同一单元被 ready 两次（热更重建）时没替换旧句柄 → 每次重建多一条巡检；</li>
 *   <li>关服时没清空 → 进程退出前仍有一批任务在排队。</li>
 * </ul>
 *
 * <h2>怎么做到"不起真调度线程"</h2>
 * 覆写 {@link ZoneOpenDayScheduler#register(ZoneResource)} 返回一个可观测的 {@link Future}，
 * 于是用例只断言句柄的建 / 换 / 撤，不碰 {@code SchedulerManager}。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link ZoneOpenDayScheduler#stopUnit} 里的 {@code jobsByUnitId.remove(...)} 改成 {@code get(...)} →
 * {@link #unitWillDestroyCancelsAndRemovesTheJob()} 红（句柄没被移除，任务数不归零）。
 */
public class ZoneOpenDaySchedulerTest {

    /** 记录每次注册出来的句柄，不真的起调度线程。 */
    private static final class FakeScheduler extends ZoneOpenDayScheduler {

        private final List<Future<?>> created = new ArrayList<Future<?>>();

        @Override
        Future<?> register(ZoneResource zoneResource) {
            Future<?> future = new CompletableFuture<Void>();
            created.add(future);
            return future;
        }
    }

    private static ZoneResource unit(int id) {
        ZoneResourceConfig config = new ZoneResourceConfig(id, "zone_db_" + id, "cache_redis1", null);
        return new ZoneResource(config, zoneIds -> Collections.<Zone>emptyList());
    }

    @Test
    public void unitReadyRegistersOneJobPerUnit() {
        FakeScheduler scheduler = new FakeScheduler();

        scheduler.startUnit(unit(70));
        scheduler.startUnit(unit(71));

        assertEquals("每个单元一条巡检", 2, scheduler.scheduledUnitCount());
        assertEquals(2, scheduler.created.size());
    }

    @Test
    public void repeatedReadyForTheSameUnitCancelsThePreviousJob() {
        FakeScheduler scheduler = new FakeScheduler();

        scheduler.startUnit(unit(70));
        scheduler.startUnit(unit(70));

        assertEquals("同一单元只保留最新一条", 1, scheduler.scheduledUnitCount());
        assertTrue("旧句柄必须被取消（否则每重建一次多一条巡检）", scheduler.created.get(0).isCancelled());
        assertFalse("新句柄仍然有效", scheduler.created.get(1).isCancelled());
    }

    @Test
    public void unitWillDestroyCancelsAndRemovesTheJob() {
        FakeScheduler scheduler = new FakeScheduler();
        scheduler.startUnit(unit(70));

        scheduler.stopUnit(unit(70));

        assertEquals("句柄必须从表里移除", 0, scheduler.scheduledUnitCount());
        assertTrue("任务必须被取消（它持有单元引用）", scheduler.created.get(0).isCancelled());
    }

    @Test
    public void stopWithoutStartIsANoOp() {
        FakeScheduler scheduler = new FakeScheduler();

        scheduler.stopUnit(unit(404));

        assertEquals(0, scheduler.scheduledUnitCount());
    }

    @Test
    public void destroyCancelsEveryJobAndClearsTheTable() {
        FakeScheduler scheduler = new FakeScheduler();
        scheduler.startUnit(unit(70));
        scheduler.startUnit(unit(71));

        scheduler.destroy();

        assertEquals("关服后不残留句柄", 0, scheduler.scheduledUnitCount());
        for (Future<?> future : scheduler.created) {
            assertTrue("全部任务都要被取消", future.isCancelled());
        }
    }
}
