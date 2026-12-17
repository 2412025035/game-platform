package com.zyd.game.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;
import com.zyd.game.risk.OnlineConcurrencyAnalyzer;

/** 在线并发分析：同 IP 计数、排除空 IP、排序、只取多号子集。 */
public class OnlineConcurrencyAnalyzerTest {

    @Test
    public void countsPeersSharingAnIp() {
        Map<Long, String> online = new LinkedHashMap<>();
        online.put(1L, "10.0.0.1");
        online.put(2L, "10.0.0.1");
        online.put(3L, "10.0.0.1");
        online.put(4L, "10.0.0.2");

        List<OnlineConcurrencyAnalyzer.Peer> peers = OnlineConcurrencyAnalyzer.analyze(online);

        assertEquals(4, peers.size());
        // 排序：号数降序，同号数按玩家 id 升序。
        assertEquals(new OnlineConcurrencyAnalyzer.Peer(1L, "10.0.0.1", 3), peers.get(0));
        assertEquals(new OnlineConcurrencyAnalyzer.Peer(2L, "10.0.0.1", 3), peers.get(1));
        assertEquals(new OnlineConcurrencyAnalyzer.Peer(3L, "10.0.0.1", 3), peers.get(2));
        assertEquals(new OnlineConcurrencyAnalyzer.Peer(4L, "10.0.0.2", 1), peers.get(3));
    }

    @Test
    public void blankAndZeroIpAreExcluded() {
        Map<Long, String> online = new LinkedHashMap<>();
        online.put(1L, null);
        online.put(2L, "  ");
        online.put(3L, "0.0.0.0");
        online.put(4L, "10.0.0.9");

        List<OnlineConcurrencyAnalyzer.Peer> peers = OnlineConcurrencyAnalyzer.analyze(online);

        assertEquals("只有有效 IP 的玩家参与", 1, peers.size());
        assertEquals(4L, peers.get(0).userId());
    }

    @Test
    public void anonymousUserIsExcluded() {
        Map<Long, String> online = new LinkedHashMap<>();
        online.put(0L, "10.0.0.1");
        online.put(5L, "10.0.0.1");

        List<OnlineConcurrencyAnalyzer.Peer> peers = OnlineConcurrencyAnalyzer.analyze(online);

        assertEquals(1, peers.size());
        assertEquals("userId=0 不算一个号", 1, peers.get(0).peers());
    }

    @Test
    public void sharedReturnsOnlyMultiAccountIps() {
        Map<Long, String> online = new LinkedHashMap<>();
        online.put(1L, "10.0.0.1");
        online.put(2L, "10.0.0.1");
        online.put(3L, "10.0.0.2");

        List<OnlineConcurrencyAnalyzer.Peer> shared =
                OnlineConcurrencyAnalyzer.shared(OnlineConcurrencyAnalyzer.analyze(online));

        assertEquals(2, shared.size());
        assertTrue(shared.stream().allMatch(peer -> peer.peers() > 1));
    }

    @Test
    public void emptyInputYieldsEmpty() {
        assertTrue(OnlineConcurrencyAnalyzer.analyze(Map.of()).isEmpty());
        assertTrue(OnlineConcurrencyAnalyzer.analyze(null).isEmpty());
    }
}
