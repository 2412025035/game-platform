package com.zyd.game.gameserver.risk.flow;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.zyd.game.gameserver.risk.flow.ResourceFlowAnalyzer.FlowEdge;
import com.zyd.game.gameserver.risk.flow.ResourceFlowAnalyzer.LedgerRow;

/** 资源流向：按命令聚合、识别转移、按玩家净流量排序。 */
public class ResourceFlowAnalyzerTest {

    @Test
    public void singleSidedCommandIsProductionOrConsumption() {
        List<FlowEdge> edges = ResourceFlowAnalyzer.analyze(List.of(
                new LedgerRow("cmd-1", 7L, "currency", 1, 100, "ACTIVITY_REWARD")));

        assertEquals(1, edges.size());
        assertEquals(100, edges.get(0).netDelta());
        assertFalse("只有一侧不是转移", edges.get(0).transferred());
    }

    @Test
    public void oppositeSidesInOneCommandAreTransfer() {
        List<FlowEdge> edges = ResourceFlowAnalyzer.analyze(List.of(
                new LedgerRow("cmd-2", 7L, "currency", 1, -40, "TRANSFER"),
                new LedgerRow("cmd-2", 8L, "currency", 1, 40, "TRANSFER")));

        assertEquals(2, edges.size());
        assertTrue("同命令下既有正又有负 = 转移", edges.stream().allMatch(FlowEdge::transferred));
        FlowEdge out = edges.get(0);
        assertEquals("净流出排在前", -40, out.netDelta());
        assertEquals(7L, out.userId());
    }

    @Test
    public void rowsOfSameUserAndItemAreSummed() {
        List<FlowEdge> edges = ResourceFlowAnalyzer.analyze(List.of(
                new LedgerRow("cmd-3", 7L, "prop", 101, 5, "GM_GRANT"),
                new LedgerRow("cmd-3", 7L, "prop", 101, 3, "GM_GRANT")));

        assertEquals(1, edges.size());
        assertEquals(8, edges.get(0).netDelta());
    }

    @Test
    public void zeroNetLegIsDropped() {
        List<FlowEdge> edges = ResourceFlowAnalyzer.analyze(List.of(
                new LedgerRow("cmd-4", 7L, "currency", 1, 10, "EXCHANGE"),
                new LedgerRow("cmd-4", 7L, "currency", 1, -10, "EXCHANGE")));

        assertTrue("净增量为 0 的腿不构成流向", edges.isEmpty());
    }

    @Test
    public void netByUserSortsDescending() {
        Map<Long, Long> net = ResourceFlowAnalyzer.netByUser(ResourceFlowAnalyzer.analyze(List.of(
                new LedgerRow("c1", 1L, "currency", 1, 100, "ACTIVITY_REWARD"),
                new LedgerRow("c2", 2L, "currency", 1, -300, "CONSUME"),
                new LedgerRow("c3", 3L, "currency", 1, 50, "ACTIVITY_REWARD"))));

        assertEquals(List.of(1L, 3L, 2L), List.copyOf(net.keySet()));
        assertEquals(-300L, net.get(2L).longValue());
    }

    @Test
    public void invalidRowIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new LedgerRow("c", 0L, "currency", 1, 1, "GM_GRANT"));
        assertThrows(IllegalArgumentException.class,
                () -> new LedgerRow(" ", 1L, "currency", 1, 1, "GM_GRANT"));
    }

    @Test
    public void emptyInput() {
        assertTrue(ResourceFlowAnalyzer.analyze(null).isEmpty());
        assertTrue(ResourceFlowAnalyzer.analyze(List.of()).isEmpty());
    }
}
