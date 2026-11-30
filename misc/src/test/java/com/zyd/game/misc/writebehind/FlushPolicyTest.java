package com.zyd.game.misc.writebehind;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.Test;

/**
 * {@link FlushPolicy} 的取值口径：<b>缺省用默认值 / 越界夹住 / 坏值降级不抛 / 改值立刻生效</b>。
 *
 * <p>四条都是「不报错但会丢数据或改行为」的形状，所以每条都要钉住。
 */
public class FlushPolicyTest {

    /** 记录每次刷库是否成功的最小目标。 */
    private static final class FakeTarget implements FlushTarget {

        private final String name;

        private int pending;

        private RuntimeException failure;

        private FakeTarget(String name) {
            this.name = name;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public long defaultIntervalMs() {
            return 1_000L;
        }

        @Override
        public long minIntervalMs() {
            return 200L;
        }

        @Override
        public long maxIntervalMs() {
            return 10_000L;
        }

        @Override
        public int pendingCount() {
            return pending;
        }

        @Override
        public FlushOutcome flush() {
            if (failure != null) {
                throw failure;
            }
            int written = pending;
            pending = 0;
            return new FlushOutcome(written, "");
        }

        @Override
        public List<Map<String, Object>> snapshotPending() {
            List<Map<String, Object>> entries = new ArrayList<>();
            for (int i = 0; i < pending; i++) {
                entries.add(Map.of("kind", "probe", "n", i));
            }
            return entries;
        }

        @Override
        public int restorePending(List<Map<String, Object>> entries) {
            pending += entries.size();
            return entries.size();
        }
    }

    private final Map<String, String> params = new HashMap<>();

    private FlushPolicy policy(String module) {
        FakeTarget target = new FakeTarget(module);
        return new FlushPolicy(target,
                (table, key) -> Optional.ofNullable(params.get(table + "." + key)));
    }

    private static List<FlushNotice> warnings(List<FlushNotice> notices) {
        List<FlushNotice> only = new ArrayList<>();
        for (FlushNotice notice : notices) {
            if (notice.warning()) {
                only.add(notice);
            }
        }
        return only;
    }

    @Test
    public void absentParamUsesDefault() {
        FlushPolicy policy = policy("mail");

        assertEquals(1_000L, policy.intervalMs());
        assertTrue("没配参数不该产出任何通知", policy.drainNotices().isEmpty());
    }

    @Test
    public void paramOverridesDefault() {
        params.put("mail.flushIntervalMs", "3000");
        FlushPolicy policy = policy("mail");

        assertEquals(3_000L, policy.intervalMs());
        List<FlushNotice> notices = policy.drainNotices();
        assertEquals(1, notices.size());
        assertFalse("间隔变化是正常事件（INFO）", notices.get(0).warning());
        assertTrue(notices.get(0).message(), notices.get(0).message().contains("1000ms → 3000ms"));
    }

    @Test
    public void outOfRangeIsClampedWithOneWarning() {
        params.put("mail.flushIntervalMs", "10");
        FlushPolicy policy = policy("mail");

        assertEquals("低于下限要夹到下限", 200L, policy.intervalMs());
        assertEquals(1, warnings(policy.drainNotices()).size());

        params.put("mail.flushIntervalMs", "3600000");
        assertEquals("上限是「崩溃最多丢多久」的兜底", 10_000L, policy.intervalMs());
    }

    @Test
    public void badValueFallsBackToDefaultWithoutThrowing() {
        params.put("mail.flushIntervalMs", "一分钟");
        FlushPolicy policy = policy("mail");

        // 本类跑在周期任务里：抛出去会让这一轮刷库被跳过，连续抛就是永不刷库。
        assertEquals(1_000L, policy.intervalMs());
        assertEquals(1_000L, policy.intervalMs());

        List<FlushNotice> warnings = warnings(policy.drainNotices());
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).message(), warnings.get(0).message().contains("一分钟"));
    }

    @Test
    public void sameBadValueIsReportedOnce() {
        params.put("mail.flushIntervalMs", "abc");
        FlushPolicy policy = policy("mail");

        for (int i = 0; i < 20; i++) {
            policy.intervalMs();
        }

        assertEquals("同一个坏值每 200ms 一条 WARN 会把日志刷满", 1, policy.drainNotices().size());
    }

    @Test
    public void changeTakesEffectImmediately() {
        FlushPolicy policy = policy("mail");
        policy.drainNotices();
        assertEquals(1_000L, policy.intervalMs());

        params.put("mail.flushIntervalMs", "5000");
        assertEquals("改值之后下一次判断就用新值（不需要重新注册任务）", 5_000L, policy.intervalMs());
    }
}
