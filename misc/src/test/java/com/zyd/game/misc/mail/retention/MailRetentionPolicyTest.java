package com.zyd.game.misc.mail.retention;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * {@link MailRetentionPolicy} 的取值边界。
 *
 * <p>这几条都是「错了会删多」的输入：保留 0 天、保留期按毫秒填、批量 0 条。
 * 它们不该等到 DELETE 发出去才发现，所以校验放在构造器里。
 */
public class MailRetentionPolicyTest {

    @Test
    public void cutoffIsNowMinusRetentionDays() {
        MailRetentionPolicy policy = new MailRetentionPolicy(30, 100);
        long now = 1_700_000_000_000L;

        assertEquals(now - 30 * MailRetentionPolicy.DAY_MS, policy.cutoffMs(now));
        assertEquals(30, policy.retentionDays());
        assertEquals(100, policy.batchSize());
    }

    @Test
    public void rejectsRetentionDaysBelowOne() {
        for (long days : new long[]{0, -1}) {
            try {
                new MailRetentionPolicy(days, 100);
                fail("保留 " + days + " 天必须被拒（0 等于「过期即删」）");
            } catch (IllegalArgumentException expected) {
                assertTrue("消息要说明为什么不能是 0：" + expected.getMessage(),
                        expected.getMessage().contains(">= 1"));
            }
        }
    }

    @Test
    public void rejectsAbsurdlyLargeRetentionDays() {
        try {
            new MailRetentionPolicy(365_001, 100);
            fail("保留天数上限必须挡住「把毫秒当天数」这类误填");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("上限"));
        }
    }

    @Test
    public void rejectsBatchSizeOutOfRange() {
        for (int size : new int[]{0, -1, MailRetentionPolicy.MAX_BATCH_SIZE + 1}) {
            try {
                new MailRetentionPolicy(30, size);
                fail("每批 " + size + " 条必须被拒");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("每批条数"));
            }
        }
    }
}
