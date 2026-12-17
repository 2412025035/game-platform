package com.zyd.game.gameserver.risk;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import com.zyd.game.gameserver.scheduler.JobContext;
import com.zyd.game.gameserver.scheduler.ScheduleType;

/** 刷新任务：固定延迟、默认周期、jobType 稳定。 */
public class RiskRefreshJobTest {

    @Test
    public void buildsFixedDelayJobWithDefaultPeriod() {
        JobContext job = RiskRefreshJob.pollJob(() -> {
        }, 0);
        assertEquals(ScheduleType.WithFixedDelay, job.scheduleType);
        assertEquals(RiskRefreshJob.DEFAULT_PERIOD_SECONDS * 1000L, job.period);
        assertEquals(RiskRefreshJob.DEFAULT_PERIOD_SECONDS * 1000L, job.delay);
        assertEquals("RiskSnapshotPoll", job.getJobType());
    }

    @Test
    public void honoursExplicitPeriod() {
        JobContext job = RiskRefreshJob.pollJob(() -> {
        }, 5);
        assertEquals(5_000L, job.period);
    }
}
