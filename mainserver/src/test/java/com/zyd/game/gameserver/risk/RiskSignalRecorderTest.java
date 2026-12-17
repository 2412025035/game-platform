package com.zyd.game.gameserver.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.misc.storage.PlatformWriteModes;
import com.zyd.game.misc.storage.append.AppendOnlyJournal;
import com.zyd.game.risk.CommandType;
import com.zyd.game.risk.RiskLevel;
import com.zyd.game.risk.RiskSignalIntervalTracker;
import com.zyd.game.risk.RiskSignalResult;
import com.zyd.game.risk.RiskSignalSamplingPolicy;

/**
 * 采集器：热路径只入队、间隔在采样之前记、采样为 0 时不入队、队列满时丢弃并计数、关闭时零开销。
 */
public class RiskSignalRecorderTest {

    private AppendOnlyJournal<RiskSignal> journal;

    private List<RiskSignal> written;

    @Before
    public void setUp() {
        PlatformWriteModes.ensureRegistered();
        written = new ArrayList<>();
        journal = new AppendOnlyJournal<>("risk_signal_log", batch -> written.addAll(batch),
                RiskSignal.CODEC, 100, 10, null);
    }

    private RiskSignalRecorder recorder(RiskSignalSamplingPolicy sampling, long[] now) {
        return new RiskSignalRecorder(journal, new RiskSignalIntervalTracker(100), sampling,
                () -> now[0]);
    }

    @Test
    public void recordOnlyEnqueuesUntilFlush() {
        long[] now = {1_000L};
        RiskSignalRecorder recorder = recorder(RiskSignalSamplingPolicy.all(), now);
        recorder.record(1L, 42L, "0_3", CommandType.GAMEPLAY, RiskLevel.L0_NORMAL,
                RiskSignalResult.ALLOWED, false);

        assertEquals("入队不写库", 0, written.size());
        journal.flush();
        assertEquals(1, written.size());
        assertEquals(42L, written.get(0).accountId());
    }

    @Test
    public void intervalIsTrackedEvenWhenNotSampled() {
        long[] now = {1_000L};
        RiskSignalIntervalTracker tracker = new RiskSignalIntervalTracker(100);
        // 普通玩家 0% 采样：一条都不落库，但间隔仍要记（否则样本间隔会被采样率放大）。
        RiskSignalRecorder none = new RiskSignalRecorder(journal, tracker,
                new RiskSignalSamplingPolicy(0.0, 0.0, 0.0), () -> now[0]);
        none.record(1L, 0L, "0_3", CommandType.GAMEPLAY, RiskLevel.L0_NORMAL,
                RiskSignalResult.ALLOWED, false);
        now[0] = 1_250L;
        none.record(1L, 0L, "0_3", CommandType.GAMEPLAY, RiskLevel.L0_NORMAL,
                RiskSignalResult.ALLOWED, false);
        journal.flush();
        assertTrue("采不到就不落库", written.isEmpty());

        // 同一个跟踪器换成全采再记一条：它带的是与上一条的真实间隔 250ms，而不是「首条」。
        RiskSignalRecorder all = new RiskSignalRecorder(journal, tracker,
                RiskSignalSamplingPolicy.all(), () -> now[0]);
        now[0] = 1_500L;
        all.record(1L, 0L, "0_3", CommandType.GAMEPLAY, RiskLevel.L0_NORMAL,
                RiskSignalResult.ALLOWED, false);
        journal.flush();
        assertEquals(1, written.size());
        assertEquals(250L, written.get(0).intervalMs());
        assertEquals(3L, written.get(0).seq());
    }

    @Test
    public void intervalAndSeqAreRecorded() {
        long[] now = {1_000L};
        RiskSignalRecorder recorder = recorder(RiskSignalSamplingPolicy.all(), now);
        recorder.record(1L, 0L, "a", CommandType.GAMEPLAY, RiskLevel.L0_NORMAL, RiskSignalResult.ALLOWED, false);
        now[0] = 1_400L;
        recorder.record(1L, 0L, "a", CommandType.GAMEPLAY, RiskLevel.L0_NORMAL, RiskSignalResult.ALLOWED, false);
        journal.flush();

        assertEquals(2, written.size());
        assertEquals(-1L, written.get(0).intervalMs());
        assertEquals(1L, written.get(0).seq());
        assertEquals(400L, written.get(1).intervalMs());
        assertEquals(2L, written.get(1).seq());
    }

    @Test
    public void zeroUserIdIsIgnored() {
        RiskSignalRecorder recorder = recorder(RiskSignalSamplingPolicy.all(), new long[] {1L});
        recorder.record(0L, 0L, "0_3", CommandType.GAMEPLAY, RiskLevel.L0_NORMAL,
                RiskSignalResult.ALLOWED, false);
        journal.flush();
        assertTrue(written.isEmpty());
    }

    @Test
    public void disabledRecorderIsZeroCostAndRecordsNothing() {
        RiskSignalRecorder disabled = RiskSignalRecorder.disabled();
        disabled.record(1L, 0L, "0_3", CommandType.GAMEPLAY, RiskLevel.L0_NORMAL,
                RiskSignalResult.ALLOWED, false);
        assertEquals(0L, disabled.droppedCount());
        assertTrue(!disabled.enabled());
    }

    @Test
    public void fullQueueDropsAndCountsInsteadOfBlocking() {
        // 容量 1、不配 outbox：第二条入队失败，必须被吞掉并计数，而不是抛给调用方。
        AppendOnlyJournal<RiskSignal> tiny = new AppendOnlyJournal<>("risk_signal_log",
                batch -> written.addAll(batch), RiskSignal.CODEC, 1, 1, null);
        RiskSignalRecorder recorder = new RiskSignalRecorder(tiny,
                new RiskSignalIntervalTracker(10), RiskSignalSamplingPolicy.all(), () -> 1L);
        recorder.record(1L, 0L, "a", CommandType.GAMEPLAY, RiskLevel.L0_NORMAL, RiskSignalResult.ALLOWED, false);
        recorder.record(1L, 0L, "b", CommandType.GAMEPLAY, RiskLevel.L0_NORMAL, RiskSignalResult.ALLOWED, false);
        assertEquals(1L, recorder.droppedCount());
    }
}
