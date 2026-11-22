package com.zyd.game.misc.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Test;

/**
 * {@link CommonConfigCache} 的读取语义与刷新语义（纯逻辑，不需要数据库）。
 *
 * <h2>为什么这些断言值得存在</h2>
 * 这几条都是"配了没生效"型缺陷，且<b>都不会报错</b>：
 * 键缺失时静默返回 {@code null}（空指针出现在很远的地方）、{@code "1"} 被当成 {@code false}、
 * 刷新失败后快照被清空（所有配置瞬间消失）、周期任务抛异常导致后续周期停掉（配置再也不刷新）。
 * 每一条都钉一条断言，改语义时先在这里红。
 *
 * <h2>它守的是什么</h2>
 * 语义必须与线上既有配置读取口径逐条一致（见 {@code CommonConfigCache} 的类注释）；
 * 本用例是这套语义的唯一守卫。
 *
 * <h2>敏感性（1:1，实测）</h2>
 * <ul>
 *   <li>把 {@code getValueAsBoolean} 改成 {@code "1".equals(...) || parseBoolean} →
 *       {@link #booleanOnlyRecognizesTrue()} 红；</li>
 *   <li>把 {@code reload()} 里失败分支改成先清空快照再抛 →
 *       {@link #failedReloadKeepsPreviousSnapshotAndRecordsFailure()} 红；</li>
 *   <li>把 {@code reloadQuietly} 的 catch 去掉 → {@link #scheduledReloadSwallowsFailure()} 红。</li>
 * </ul>
 */
public class CommonConfigCacheTest {

    private static List<String> row(String name, String value) {
        return Arrays.asList(name, value);
    }

    private static FakeConfigRowSource sourceWith(List<String> events, List<List<String>> rows) {
        FakeConfigRowSource source = new FakeConfigRowSource(events);
        source.setRows(rows);
        return source;
    }

    @Test
    public void missingKeyReturnsDefaultValue() {
        CommonConfigCache cache = new CommonConfigCache(sourceWith(null, Collections.<List<String>>emptyList()));
        cache.reload();

        assertEquals("字符串：键缺失返回默认值", "fallback", cache.getValueAsString("absent", "fallback"));
        assertEquals("int：键缺失返回默认值", 7, cache.getValueAsInt("absent", 7));
        assertEquals("long：键缺失返回默认值", 9L, cache.getValueAsLong("absent", 9L));
        assertTrue("boolean：键缺失返回默认值", cache.getValueAsBoolean("absent", true));
        assertFalse("boolean：键缺失返回默认值", cache.getValueAsBoolean("absent", false));
    }

    @Test
    public void missingKeyWithoutDefaultThrows() {
        CommonConfigCache cache = new CommonConfigCache(sourceWith(null, Collections.<List<String>>emptyList()));
        cache.reload();

        try {
            cache.getValueAsString("absent");
            fail("无默认值的 getValueAsString 在键缺失时必须抛异常，不能静默返回 null");
        } catch (IllegalArgumentException expected) {
            assertTrue("异常消息里必须带键名，否则不知道是哪一条配置缺了：" + expected.getMessage(),
                    expected.getMessage().contains("absent"));
        }
    }

    @Test
    public void booleanOnlyRecognizesTrue() {
        CommonConfigCache cache = new CommonConfigCache(sourceWith(null, Arrays.asList(
                row("a", "true"),
                row("b", "TRUE"),
                row("c", " true "),
                row("d", "1"),
                row("e", "yes"),
                row("f", "on"),
                row("g", "false"),
                row("h", ""))));
        cache.reload();

        assertTrue("\"true\"", cache.getValueAsBoolean("a", false));
        assertTrue("\"TRUE\"（忽略大小写）", cache.getValueAsBoolean("b", false));
        assertTrue("\" true \"（两侧空白被裁掉）", cache.getValueAsBoolean("c", false));
        assertFalse("最容易被误读的一条：\"1\" 是 false", cache.getValueAsBoolean("d", true));
        assertFalse("\"yes\" 是 false", cache.getValueAsBoolean("e", true));
        assertFalse("\"on\" 是 false", cache.getValueAsBoolean("f", true));
        assertFalse("\"false\" 是 false", cache.getValueAsBoolean("g", true));
        assertFalse("空串是 false", cache.getValueAsBoolean("h", true));
    }

    @Test
    public void intAndLongTrimWhitespaceAndRejectGarbage() {
        CommonConfigCache cache = new CommonConfigCache(sourceWith(null, Arrays.asList(
                row("int", " 42 "),
                row("long", " 9000000000 "),
                row("bad", "4x"))));
        cache.reload();

        assertEquals("int 先 trim 再 parseInt", 42, cache.getValueAsInt("int", 0));
        assertEquals("long 先 trim 再 parseLong", 9000000000L, cache.getValueAsLong("long", 0L));
        try {
            cache.getValueAsInt("bad", 0);
            fail("值不是数字时必须抛 NumberFormatException —— 那是配置写错，不能悄悄用默认值");
        } catch (NumberFormatException expected) {
            // 预期
        }
    }

    @Test
    public void reloadReplacesWholeSnapshot() {
        FakeConfigRowSource source = sourceWith(null, Arrays.asList(row("a", "1"), row("b", "2")));
        CommonConfigCache cache = new CommonConfigCache(source);
        assertEquals("首次 reload 返回键数量", 2, cache.reload());
        assertEquals("1", cache.getValueAsString("a"));

        source.setRows(Arrays.asList(row("a", "10"), row("c", "3")));
        assertEquals(2, cache.reload());

        assertEquals("已存在的键被新值覆盖", "10", cache.getValueAsString("a"));
        assertEquals("新键可见", "3", cache.getValueAsString("c"));
        assertFalse("旧快照里被删掉的键必须消失（整体替换，不是合并）",
                cache.getKeys().contains("b"));
    }

    @Test
    public void failedReloadKeepsPreviousSnapshotAndRecordsFailure() {
        FakeConfigRowSource source = sourceWith(null, Arrays.asList(row("a", "1")));
        CommonConfigCache cache = new CommonConfigCache(source);
        cache.reload();
        assertNull("成功之后没有失败记录", cache.lastReloadFailure());

        source.failWith(new IllegalStateException("数据库连不上"));
        try {
            cache.reload();
            fail("刷新失败必须向上抛：吞掉会让\"配置停在旧值\"变得无声");
        } catch (IllegalStateException expected) {
            assertEquals("数据库连不上", expected.getMessage());
        }

        assertEquals("旧快照必须保留 —— 否则一次连库抖动等于所有配置消失",
                "1", cache.getValueAsString("a"));
        assertNotNull("失败原因要留在 lastReloadFailure 上给健康检查取", cache.lastReloadFailure());

        source.failWith(null);
        cache.reload();
        assertNull("下一次成功之后失败记录要清掉，否则健康检查永远报红", cache.lastReloadFailure());
    }

    /**
     * 轮数 / 失败数 / 结束时刻 —— 「热更到底在不在跑」的唯一判据（GM {@code print_info} 读的就是它）。
     *
     * <p><b>为什么这条值得单独测</b>：v1 热更的教训是「跑没跑看不出来，于是没人敢信」。
     * 计数器如果只加在成功分支上，会得到「一直失败但轮数不动」的假象；只加在失败分支上则相反。
     *
     * <p><b>敏感性（1:1）</b>：把 {@code reload()} 开头的 {@code reloadCount.incrementAndGet()} 删掉 →
     * 这条红；把失败分支的 {@code reloadFailureCount.incrementAndGet()} 删掉 → 失败计数那段红。
     */
    @Test
    public void reloadCountersTrackAttemptsAndFailures() {
        FakeConfigRowSource source = sourceWith(null, Arrays.asList(row("a", "1")));
        CommonConfigCache cache = new CommonConfigCache(source);
        assertEquals("未刷新过：轮数 0", 0L, cache.getReloadCount());
        assertEquals("未刷新过：失败 0", 0L, cache.getReloadFailureCount());
        assertEquals("未刷新过：没有结束时刻", 0L, cache.getLastReloadFinishedAtMS());

        cache.reload();
        assertEquals("一次成功算一轮", 1L, cache.getReloadCount());
        assertEquals(0L, cache.getReloadFailureCount());
        assertTrue("成功后要记结束时刻", cache.getLastReloadFinishedAtMS() > 0L);
        assertTrue("状态串要带轮数与失败数：" + cache.status(),
                cache.status().contains("rounds=1") && cache.status().contains("failures=0"));

        source.failWith(new IllegalStateException("boom"));
        try {
            cache.reload();
            fail("刷新失败必须抛");
        } catch (IllegalStateException expected) {
            // 预期
        }
        assertEquals("失败也算一轮（否则「一直在失败」看起来像「没在跑」）", 2L, cache.getReloadCount());
        assertEquals(1L, cache.getReloadFailureCount());
        assertTrue("状态串要带最近失败类型：" + cache.status(),
                cache.status().contains("failures=1")
                        && cache.status().contains("lastFailure=IllegalStateException"));
    }

    @Test
    public void reloadRejectsMalformedRowsWithoutLosingSnapshot() {
        FakeConfigRowSource source = sourceWith(null, Arrays.asList(row("a", "1")));
        CommonConfigCache cache = new CommonConfigCache(source);
        cache.reload();

        List<List<List<String>>> malformed = new ArrayList<List<List<String>>>();
        malformed.add(Collections.singletonList(Collections.singletonList("only-one-column")));
        malformed.add(Collections.singletonList(null));
        malformed.add(Collections.singletonList(Arrays.asList("  ", "value")));
        List<String> descriptions = Arrays.asList("只有 1 列", "整行是 null", "Name 是空白");

        for (int i = 0; i < malformed.size(); i++) {
            source.setRows(malformed.get(i));
            try {
                cache.reload();
                fail(descriptions.get(i) + " 必须被拒绝（否则会写进一张查不到来源的表）");
            } catch (IllegalStateException expected) {
                assertTrue("异常消息要能定位：" + expected.getMessage(),
                        expected.getMessage().contains("CommonConfigCache"));
            }
            assertEquals(descriptions.get(i) + " 失败后旧快照必须保留", "1", cache.getValueAsString("a"));
        }
    }

    @Test
    public void startReloadSchedulerReloadsBeforeScheduling() {
        List<String> events = new ArrayList<String>();
        FakeConfigRowSource source = sourceWith(events, Arrays.asList(row("a", "1")));
        RecordingReloadScheduler scheduler = new RecordingReloadScheduler(events);
        CommonConfigCache cache = new CommonConfigCache(source);

        cache.startReloadScheduler(scheduler, 30);

        assertEquals("顺序必须是先 reload 再调度：否则前 30 秒所有键都读不到，"
                + "无默认值的 getter 会直接抛异常（表现为启动即失败）",
                Arrays.asList("query", "schedule"), events);
        assertEquals("周期原样传给调度器", Collections.singletonList(30L), scheduler.periods());
        assertEquals("调度之前就已经能读到值", "1", cache.getValueAsString("a"));
    }

    @Test
    public void scheduledReloadSwallowsFailure() {
        List<String> events = new ArrayList<String>();
        FakeConfigRowSource source = sourceWith(events, Arrays.asList(row("a", "1")));
        RecordingReloadScheduler scheduler = new RecordingReloadScheduler(events);
        CommonConfigCache cache = new CommonConfigCache(source);
        cache.startReloadScheduler(scheduler, 30);

        source.failWith(new IllegalStateException("库挂了"));
        scheduler.runLastTask();

        assertEquals("周期任务必须吞掉异常：抛出去会让调度器停掉后续周期，"
                + "那才是\"配置再也不刷新了\"最常见的原因", "1", cache.getValueAsString("a"));
        assertNotNull("但失败原因要留痕", cache.lastReloadFailure());
    }

    @Test
    public void stopReloadSchedulerIsIdempotentAndRestartCancelsOldHandle() {
        FakeConfigRowSource source = sourceWith(null, Arrays.asList(row("a", "1")));
        RecordingReloadScheduler scheduler = new RecordingReloadScheduler(null);
        CommonConfigCache cache = new CommonConfigCache(source);

        cache.stopReloadScheduler();
        assertEquals("未启动时 stop 是空操作", 0, scheduler.periods().size());

        cache.startReloadScheduler(scheduler, 30);
        cache.stopReloadScheduler();
        cache.stopReloadScheduler();
        assertEquals("stop 幂等：句柄只被 cancel 一次", 1, scheduler.handle(0).cancelCount());

        cache.startReloadScheduler(scheduler, 60);
        assertEquals("重复启动会取消旧句柄（否则会有两条周期任务同时刷同一张表）",
                1, scheduler.handle(0).cancelCount());
        assertEquals(Collections.singletonList(60L), scheduler.periods().subList(1, 2));
    }

    @Test
    public void periodMustBePositive() {
        FakeConfigRowSource source = sourceWith(null, Collections.<List<String>>emptyList());
        CommonConfigCache cache = new CommonConfigCache(source);
        RecordingReloadScheduler scheduler = new RecordingReloadScheduler(null);
        try {
            cache.startReloadScheduler(scheduler, 0);
            fail("周期 0 必须被拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("periodSeconds"));
        }
        assertEquals("参数非法时不要先读库再抛（那会让调用方以为只是没调度）", 0, source.queryCount());
        assertEquals(0, scheduler.periods().size());
    }

    @Test
    public void keysAndSnapshotAreReadOnlyAndSorted() {
        CommonConfigCache cache = new CommonConfigCache(sourceWith(null, Arrays.asList(
                row("zeta", "1"), row("alpha", "2"), row("mike", "3"))));
        cache.reload();

        Set<String> keys = cache.getKeys();
        assertEquals("键按字典序（诊断输出要稳定，否则 diff 全是噪音）",
                Arrays.asList("alpha", "mike", "zeta"), new ArrayList<String>(keys));

        Map<String, String> snapshot = cache.snapshot();
        assertEquals(3, snapshot.size());
        try {
            snapshot.put("hack", "1");
            fail("快照必须是只读视图：能改就等于\"配置在运行期漂移\"，而那种漂移没有日志");
        } catch (UnsupportedOperationException expected) {
            // 预期
        }
    }

    @Test
    public void constructorRejectsNullSource() {
        try {
            new CommonConfigCache(null);
            fail("数据来源不能为 null");
        } catch (NullPointerException expected) {
            assertTrue(expected.getMessage().contains("rowSource"));
        }
    }
}
