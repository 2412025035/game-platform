package com.zyd.game.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Test;

import com.zyd.game.risk.ResourceFlowGraphAnalyzer.Group;
import com.zyd.game.risk.ResourceFlowGraphAnalyzer.Kind;
import com.zyd.game.risk.ResourceFlowGraphAnalyzer.Settings;
import com.zyd.game.risk.ResourceFlowGraphAnalyzer.Transfer;

/** 三类结构：汇聚、环路、高频，以及边界。 */
public class ResourceFlowGraphAnalyzerTest {

    private static final Settings SETTINGS = new Settings(3, 0, 600, 5);

    private static Transfer t(long from, long to, long amount, long tsMs) {
        return new Transfer(from, to, "currency", amount, tsMs);
    }

    @Test
    public void emptyInputYieldsNothing() {
        assertTrue(ResourceFlowGraphAnalyzer.analyze(null, SETTINGS).isEmpty());
        assertTrue(ResourceFlowGraphAnalyzer.analyze(List.of(), SETTINGS).isEmpty());
    }

    @Test
    public void convergenceNeedsEnoughSources() {
        List<Transfer> twoSources = List.of(t(1, 100, 10, 0), t(2, 100, 10, 1));
        assertTrue(kinds(ResourceFlowGraphAnalyzer.analyze(twoSources, SETTINGS)).isEmpty());

        List<Transfer> threeSources = List.of(t(1, 100, 10, 0), t(2, 100, 20, 1), t(3, 100, 30, 2));
        List<Group> groups = ResourceFlowGraphAnalyzer.analyze(threeSources, SETTINGS);
        assertEquals(1, groups.size());
        Group group = groups.get(0);
        assertEquals(Kind.CONVERGENCE, group.kind());
        assertEquals(java.util.Set.of(1L, 2L, 3L, 100L), group.ids());
        assertEquals(60, group.weight());
    }

    @Test
    public void convergenceRespectsAmountFloor() {
        Settings floor = new Settings(3, 100, 600, 5);
        List<Transfer> small = List.of(t(1, 100, 10, 0), t(2, 100, 10, 1), t(3, 100, 10, 2));
        assertTrue(kinds(ResourceFlowGraphAnalyzer.analyze(small, floor)).isEmpty());
        List<Transfer> big = List.of(t(1, 100, 40, 0), t(2, 100, 40, 1), t(3, 100, 40, 2));
        assertEquals(java.util.Set.of(Kind.CONVERGENCE), kinds(ResourceFlowGraphAnalyzer.analyze(big, floor)));
    }

    @Test
    public void cycleIsDetectedAsStronglyConnectedComponent() {
        List<Transfer> ring = List.of(t(1, 2, 10, 0), t(2, 3, 10, 1), t(3, 1, 10, 2));
        List<Group> groups = ResourceFlowGraphAnalyzer.analyze(ring, SETTINGS);
        Group cycle = groups.stream().filter(g -> g.kind() == Kind.CYCLE).findFirst().orElseThrow();
        assertEquals(java.util.Set.of(1L, 2L, 3L), cycle.ids());
        assertEquals(30, cycle.weight());
    }

    @Test
    public void acyclicChainIsNotACycle() {
        List<Transfer> chain = List.of(t(1, 2, 10, 0), t(2, 3, 10, 1));
        assertTrue(kinds(ResourceFlowGraphAnalyzer.analyze(chain, SETTINGS)).isEmpty());
    }

    @Test
    public void burstUsesSlidingWindow() {
        // 5 次落在 10 分钟内 → 命中；同样 5 次但跨度 20 分钟 → 不命中。
        List<Transfer> dense = List.of(t(1, 2, 1, 0), t(1, 2, 1, 60_000), t(1, 2, 1, 120_000),
                t(1, 2, 1, 180_000), t(1, 2, 1, 240_000));
        List<Group> groups = ResourceFlowGraphAnalyzer.analyze(dense, SETTINGS);
        Group burst = groups.stream().filter(g -> g.kind() == Kind.BURST).findFirst().orElseThrow();
        assertEquals(5, burst.weight());

        List<Transfer> sparse = List.of(t(1, 2, 1, 0), t(1, 2, 1, 300_000), t(1, 2, 1, 600_000),
                t(1, 2, 1, 900_000), t(1, 2, 1, 1_200_000));
        assertTrue(kinds(ResourceFlowGraphAnalyzer.analyze(sparse, SETTINGS)).isEmpty());
    }

    @Test
    public void resultsAreSortedByWeightDescending() {
        List<Transfer> mixed = List.of(
                t(1, 2, 1, 0), t(1, 2, 1, 1), t(1, 2, 1, 2), t(1, 2, 1, 3), t(1, 2, 1, 4),
                t(10, 50, 100, 0), t(11, 50, 100, 1), t(12, 50, 100, 2));
        List<Group> groups = ResourceFlowGraphAnalyzer.analyze(mixed, SETTINGS);
        for (int i = 1; i < groups.size(); i++) {
            assertTrue(groups.get(i - 1).weight() >= groups.get(i).weight());
        }
    }

    @Test(expected = IllegalArgumentException.class)
    public void transferRejectsSelfLoop() {
        t(1, 1, 1, 0);
    }

    @Test(expected = IllegalArgumentException.class)
    public void transferRejectsNonPositiveAmount() {
        t(1, 2, 0, 0);
    }

    @Test(expected = IllegalArgumentException.class)
    public void settingsRejectTooFewSources() {
        new Settings(1, 0, 600, 5);
    }

    private static java.util.Set<Kind> kinds(List<Group> groups) {
        java.util.Set<Kind> kinds = new java.util.HashSet<>();
        groups.forEach(group -> kinds.add(group.kind()));
        return kinds;
    }
}
