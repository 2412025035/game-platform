package com.zyd.game.gm.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 组合实体来源：去重保序、有界、单个失败不影响其他。
 */
class EntitySourcesTest {

    private static EntitySource source(String name, String[]... pairs) {
        return new EntitySource() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public List<String[]> entities() {
                return List.of(pairs);
            }
        };
    }

    @Test
    void mergesAndDeduplicatesInOrder() {
        EntitySources merged = EntitySources.of(
                source("a", new String[] { "u", "1" }, new String[] { "u", "2" }),
                source("b", new String[] { "u", "2" }, new String[] { "d", "fp" }));
        List<String[]> entities = merged.entities();
        assertEquals(3, entities.size());
        assertEquals("1", entities.get(0)[1]);
        assertEquals("2", entities.get(1)[1]);
        assertEquals("fp", entities.get(2)[1]);
    }

    @Test
    void isBounded() {
        EntitySources merged = EntitySources.of(2,
                source("a", new String[] { "u", "1" }, new String[] { "u", "2" }, new String[] { "u", "3" }));
        assertEquals(2, merged.entities().size());
    }

    @Test
    void oneFailingSourceDoesNotStopTheRest() {
        EntitySource broken = new EntitySource() {
            @Override
            public String name() {
                return "broken";
            }

            @Override
            public List<String[]> entities() {
                throw new IllegalStateException("db down");
            }
        };
        EntitySources merged = EntitySources.of(broken, source("ok", new String[] { "u", "7" }));
        List<String[]> entities = merged.entities();
        assertEquals(1, entities.size());
        assertEquals("7", entities.get(0)[1]);
    }

    @Test
    void nullAndMalformedEntriesAreSkipped() {
        EntitySource messy = () -> java.util.Arrays.asList(null, new String[] { "u" },
                new String[] { null, "1" }, new String[] { "u", "2" });
        EntitySources merged = EntitySources.of(messy);
        List<String[]> entities = merged.entities();
        assertEquals(1, entities.size());
        assertEquals("2", entities.get(0)[1]);
    }

    @Test
    void emptySourcesGiveEmptyList() {
        assertTrue(EntitySources.of().entities().isEmpty());
        assertTrue(EntitySources.of((EntitySource) null).entities().isEmpty());
    }

    @Test
    void namesAreReported() {
        assertEquals(List.of("a", "b"), EntitySources.of(source("a"), source("b")).sourceNames());
    }
}
