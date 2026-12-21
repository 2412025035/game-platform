package com.zyd.game.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.zyd.game.risk.CommandSequenceFeatures.Event;
import com.zyd.game.risk.CommandSequenceFeatures.Features;

/** 间隔统计、自相关、连击与机械度的边界。 */
public class CommandSequenceFeaturesTest {

    @Test
    public void emptyInputYieldsNothing() {
        assertTrue(CommandSequenceFeatures.analyze(null).isEmpty());
        assertTrue(CommandSequenceFeatures.analyze(List.of()).isEmpty());
    }

    @Test
    public void singleEventHasNoIntervals() {
        Features features = CommandSequenceFeatures.analyze(List.of(new Event("march", 1000))).get("march");
        assertEquals(1, features.count());
        assertEquals(-1, features.meanIntervalMs(), 0);
        assertEquals(0, features.machineLikeness(), 0);
    }

    @Test
    public void regularIntervalsLookMachineLike() {
        // 每 1000ms 一次，共 11 次。
        List<Event> events = new java.util.ArrayList<>();
        for (int i = 0; i < 11; i++) {
            events.add(new Event("march", i * 1000L));
        }
        Features features = CommandSequenceFeatures.analyze(events).get("march");
        assertEquals(1000, features.meanIntervalMs(), 0.001);
        assertEquals(0, features.stdevIntervalMs(), 0.001);
        assertEquals(0, features.coefficientOfVariation(), 0.001);
        assertEquals(1, features.lag1Autocorrelation(), 0.001);
        assertEquals(10, features.longestRegularRun());
        assertTrue("恒定节奏应接近 1：" + features.machineLikeness(), features.machineLikeness() > 0.9);
    }

    @Test
    public void jitteryIntervalsLookHumanLike() {
        long[] offsets = {0, 700, 2300, 2900, 4100, 4400, 6300, 6900, 8100, 8500, 10200, 10800};
        List<Event> events = new java.util.ArrayList<>();
        for (long offset : offsets) {
            events.add(new Event("march", offset));
        }
        Features features = CommandSequenceFeatures.analyze(events).get("march");
        assertTrue("人手间隔变异系数应明显偏高：" + features.coefficientOfVariation(),
                features.coefficientOfVariation() > 0.3);
        assertTrue("抖动的序列不应被当成机械：" + features.machineLikeness(),
                features.machineLikeness() < 0.75);
    }

    @Test
    public void shortSequencesStayNeutral() {
        Features features = CommandSequenceFeatures.analyze(List.of(
                new Event("build", 0), new Event("build", 1000), new Event("build", 2000)))
                .get("build");
        assertEquals(0, features.machineLikeness(), 0);
        assertEquals(0, features.lag1Autocorrelation(), 0);
    }

    @Test
    public void commandTypesAreSeparatedAndSorted() {
        List<Event> events = List.of(
                new Event("scout", 0), new Event("march", 0),
                new Event("scout", 500), new Event("march", 500));
        Map<String, Features> features = CommandSequenceFeatures.analyze(events);
        assertEquals(List.of("march", "scout"), List.copyOf(features.keySet()));
        assertEquals(2, features.get("march").count());
    }

    @Test
    public void eventsMayArriveOutOfOrder() {
        List<Event> events = List.of(
                new Event("march", 3000), new Event("march", 1000), new Event("march", 2000),
                new Event("march", 4000));
        Features features = CommandSequenceFeatures.analyze(events).get("march");
        assertEquals(1000, features.meanIntervalMs(), 0.001);
    }

    @Test(expected = IllegalArgumentException.class)
    public void eventRejectsBlankCommand() {
        new Event(" ", 0);
    }
}
