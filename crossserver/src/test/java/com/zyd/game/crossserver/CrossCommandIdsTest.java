package com.zyd.game.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * 幂等键：确定性、不含时间、必须带业务身份。
 */
public class CrossCommandIdsTest {

    @Test
    public void sameInputsShouldProduceSameKey() {
        String first = CrossCommandIds.of("bargain", "2026-W50", "order-42", 1001L);
        String second = CrossCommandIds.of("bargain", "2026-W50", "order-42", 1001L);
        assertEquals(first, second);
        assertEquals("cross:bargain:2026-W50:order-42:1001", first);
    }

    @Test
    public void userlessCommandShouldOmitUserSuffix() {
        assertEquals("cross:alliance_boss:2026-W50:round-3",
                CrossCommandIds.of("alliance_boss", "2026-W50", "round-3", 0L));
    }

    @Test
    public void differentPeriodShouldNotCollide() {
        assertTrue(!CrossCommandIds.of("bargain", "2026-W50", "order-42", 1001L)
                .equals(CrossCommandIds.of("bargain", "2026-W51", "order-42", 1001L)));
    }

    @Test
    public void missingIdentityShouldFailLoudly() {
        assertFails(null, "p", "b", 1L, "purpose");
        assertFails("x", null, "b", 1L, "periodKey");
        assertFails("x", "p", " ", 1L, "bizSeq");
    }

    private static void assertFails(String purpose, String periodKey, String bizSeq, long userId,
                                    String fragment) {
        try {
            CrossCommandIds.of(purpose, periodKey, bizSeq, userId);
            fail("缺业务身份必须抛：否则重试没有判重依据");
        } catch (IllegalArgumentException expected) {
            assertTrue("消息应含「" + fragment + "」，实际：" + expected.getMessage(),
                    expected.getMessage().contains(fragment));
        }
    }
}
