package com.zyd.game.gameserver.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.misc.storage.PlatformWriteModes;
import com.zyd.game.misc.storage.append.AppendOnlyJournal;
import com.zyd.game.risk.RiskSignalIntervalTracker;
import com.zyd.game.risk.RiskSignalSamplingPolicy;

/** 在线并发任务：发布结果、只对同 IP 多号补全采信号、采集失败不影响计算。 */
public class RiskOnlineConcurrencyJobTest {

    private List<RiskSignal> written;

    private RiskSignalRecorder recorder;

    @Before
    public void setUp() {
        PlatformWriteModes.ensureRegistered();
        RiskOnlineConcurrency.reset();
        written = new ArrayList<>();
        journal = new AppendOnlyJournal<>("risk_signal_log",
                batch -> written.addAll(batch), RiskSignal.CODEC, 100, 10, null);
        recorder = new RiskSignalRecorder(journal, new RiskSignalIntervalTracker(100),
                RiskSignalSamplingPolicy.none(), () -> 1_000L);
    }

    private AppendOnlyJournal<RiskSignal> journal;

    private static Map<Long, String> online(Object... pairs) {
        Map<Long, String> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((Long) pairs[i], (String) pairs[i + 1]);
        }
        return map;
    }

    @Test
    public void publishesAllAndRecordsOnlySharedIps() {
        Map<Long, String> online = online(1L, "10.0.0.1", 2L, "10.0.0.1", 3L, "10.0.0.2");
        RiskOnlineConcurrencyJob job = new RiskOnlineConcurrencyJob(online, online::get, recorder);

        job.run();
        journal.flush();

        assertEquals("结果发布全部有效玩家", 3, RiskOnlineConcurrency.latest().size());
        assertEquals("只有同 IP 多号的两人被强制采样", 2, written.size());
        assertTrue(written.stream().allMatch(s -> s.cmd().equals(RiskOnlineConcurrencyJob.CMD)));
        assertTrue(written.stream().allMatch(s -> s.userId() == 1L || s.userId() == 2L));
    }

    @Test
    public void noSharedIpRecordsNothing() {
        Map<Long, String> online = online(1L, "10.0.0.1", 2L, "10.0.0.2");
        RiskOnlineConcurrencyJob job = new RiskOnlineConcurrencyJob(online, online::get, recorder);

        job.run();

        assertEquals(2, RiskOnlineConcurrency.latest().size());
        assertTrue(written.isEmpty());
    }

    @Test
    public void nullRecorderStillComputes() {
        Map<Long, String> online = online(1L, "10.0.0.1", 2L, "10.0.0.1");
        new RiskOnlineConcurrencyJob(online, online::get, null).run();
        assertEquals(2, RiskOnlineConcurrency.latest().size());
    }

    @Test
    public void ipLookupFailureDoesNotAbortRound() {
        Map<Long, String> online = online(1L, "10.0.0.1", 2L, "10.0.0.1");
        RiskOnlineConcurrencyJob job = new RiskOnlineConcurrencyJob(online,
                userId -> {
                    if (userId == 2L) {
                        throw new IllegalStateException("session gone");
                    }
                    return online.get(userId);
                }, recorder);
        // ipOf 只用于生产入口；这里验证 run 本身不抛。
        job.run();
        assertEquals(2, RiskOnlineConcurrency.latest().size());
    }
}
