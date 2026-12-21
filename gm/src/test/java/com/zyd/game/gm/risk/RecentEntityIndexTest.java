package com.zyd.game.gm.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * 最近实体索引：去重、有界、最旧的被淘汰。
 */
class RecentEntityIndexTest {

    @Test
    void deduplicatesAndMovesToNewest() {
        RecentEntityIndex index = new RecentEntityIndex(2);
        index.touch("u", "1");
        index.touch("u", "2");
        index.touch("u", "1");
        assertEquals(2, index.size());
        var entities = index.entities();
        assertEquals("2", entities.get(0)[1]);
        assertEquals("1", entities.get(1)[1]);
    }

    @Test
    void evictsOldestBeyondCapacity() {
        RecentEntityIndex index = new RecentEntityIndex(2);
        index.touch("u", "1");
        index.touch("u", "2");
        index.touch("u", "3");
        assertEquals(2, index.size());
        var entities = index.entities();
        assertEquals("2", entities.get(0)[1]);
        assertEquals("3", entities.get(1)[1]);
    }

    @Test
    void nullsAreIgnoredAndCapacityMustBePositive() {
        RecentEntityIndex index = new RecentEntityIndex(1);
        index.touch(null, "1");
        index.touch("u", null);
        assertEquals(0, index.size());
        assertThrows(IllegalArgumentException.class, () -> new RecentEntityIndex(0));
    }
}
