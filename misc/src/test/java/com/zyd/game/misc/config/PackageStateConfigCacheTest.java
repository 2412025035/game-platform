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

import org.junit.Test;

/**
 * {@link PackageStateConfigCache} / {@link PackageStateConfig} / {@link TagsConfig} 的语义
 * （纯逻辑，不需要数据库）。
 *
 * <h2>最值得记的一条</h2>
 * {@code IsUsing} 在库里是 {@code tinyint(4)}，JDBC 取字符串是 {@code "1"}。
 * 若用 {@link Boolean#parseBoolean(String)} 解析，{@code "1"} 会变成 {@code false} ——
 * <b>所有行都不会进缓存</b>，表现是"包状态配置配了没生效"，且没有任何报错。
 * {@link #isUsingColumnIsTinyintSoOneMeansTrue()} 就是这条的守卫。
 *
 * <h2>敏感性（1:1，实测）</h2>
 * <ul>
 *   <li>把 {@code parseUsing} 改回 {@code Boolean.parseBoolean} → {@link #isUsingColumnIsTinyintSoOneMeansTrue()}
 *       与 {@link #onlyUsingRowsEnterTheCache()} 同时红；</li>
 *   <li>调换 {@code SELECT_ALL_SQL} 里 {@code HiddenZoneTags} 与 {@code DenyZoneTags} 的顺序 →
 *       {@link #tagsAreSplitByHashAndMappedByColumnOrder()} 红（标签读串，但不报错）。</li>
 * </ul>
 */
public class PackageStateConfigCacheTest {

    private static List<String> row(int envId, String packageId, String version,
                                    String allowedZone, String hiddenZone, String denyZone,
                                    String allowedNotice, String hiddenNotice, String denyNotice,
                                    String isUsing) {
        return Arrays.asList(String.valueOf(envId), packageId, version,
                allowedZone, hiddenZone, denyZone,
                allowedNotice, hiddenNotice, denyNotice, isUsing);
    }

    private static List<String> usingRow(int envId, String packageId, String version) {
        return row(envId, packageId, version, "a", "", "", "", "", "", "1");
    }

    private static FakeConfigRowSource sourceWith(List<String> events, List<List<String>> rows) {
        FakeConfigRowSource source = new FakeConfigRowSource(events);
        source.setRows(rows);
        return source;
    }

    @Test
    public void isUsingColumnIsTinyintSoOneMeansTrue() {
        PackageStateConfig fromOne = PackageStateConfig.fromRow(
                row(1, "100", "1.0.0", "", "", "", "", "", "", "1"));
        PackageStateConfig fromTrue = PackageStateConfig.fromRow(
                row(1, "100", "1.0.0", "", "", "", "", "", "", " true "));
        PackageStateConfig fromZero = PackageStateConfig.fromRow(
                row(1, "100", "1.0.0", "", "", "", "", "", "", "0"));
        PackageStateConfig fromNull = PackageStateConfig.fromRow(
                row(1, "100", "1.0.0", "", "", "", "", "", "", null));

        assertTrue("tinyint 的 \"1\" 必须是 true —— Boolean.parseBoolean(\"1\") 是 false，"
                + "用它解析会让所有行都进不了缓存", fromOne.isUsing());
        assertTrue("字符型列的 \"true\" 也要能用", fromTrue.isUsing());
        assertFalse("\"0\" 是 false", fromZero.isUsing());
        assertFalse("NULL 是 false", fromNull.isUsing());
    }

    @Test
    public void onlyUsingRowsEnterTheCache() {
        PackageStateConfigCache cache = new PackageStateConfigCache(sourceWith(null, Arrays.asList(
                usingRow(1, "100", "1.0.0"),
                row(1, "100", "1.0.1", "a", "", "", "", "", "", "0"),
                usingRow(2, "200", "2.0.0"))));

        assertEquals("只有 IsUsing=1 的行进缓存（外部实现的判据）", 2, cache.reload());
        assertEquals(2, cache.getAllPackStateConfigMap().size());
        assertNotNull(cache.getPackageStateConfig(1, "100", "1.0.0"));
        assertNull("IsUsing=0 的行查不到 —— 排查时先看表里那一行是不是 0，别怀疑缓存没刷新",
                cache.getPackageStateConfig(1, "100", "1.0.1"));
        assertNotNull(cache.getPackageStateConfig(2, "200", "2.0.0"));
    }

    @Test
    public void buildKeyUsesUnderscoreAndMatchesLookup() {
        assertEquals("主键格式 envId_packageId_version，分隔符是下划线",
                "1_100_1.0.0", PackageStateConfig.buildKey(1, "100", "1.0.0"));

        PackageStateConfigCache cache = new PackageStateConfigCache(sourceWith(null,
                Collections.singletonList(usingRow(1, "100", "1.0.0"))));
        cache.reload();

        PackageStateConfig config = cache.getPackageStateConfig(1, "100", "1.0.0");
        assertNotNull(config);
        assertEquals("key() 与 buildKey 必须一致，否则按字符串查会永远查不到",
                "1_100_1.0.0", config.key());
        assertEquals("按拼好的键查也要命中", config, cache.getPackageStateConfig("1_100_1.0.0"));
        assertNull("前导零是另一条配置（数据库列曾是 int，入库时不要带前导零）",
                cache.getPackageStateConfig(1, "0100", "1.0.0"));
    }

    @Test
    public void tagsAreSplitByHashAndMappedByColumnOrder() {
        PackageStateConfigCache cache = new PackageStateConfigCache(sourceWith(null, Collections.singletonList(
                row(1, "100", "1.0.0",
                        "a#b##c", "h1", "d1#d2",
                        "n1#n2", "", "nd", "1"))));
        cache.reload();

        PackageStateConfig config = cache.getPackageStateConfig(1, "100", "1.0.0");
        TagsConfig zone = config.getZoneTagsConfig();
        assertEquals("按 # 拆分、忽略空项、保持书写顺序",
                Arrays.asList("a", "b", "c"), new ArrayList<String>(zone.getAllowedTags()));
        assertEquals(Arrays.asList("h1"), new ArrayList<String>(zone.getHiddenTags()));
        assertEquals(Arrays.asList("d1", "d2"), new ArrayList<String>(zone.getDenyTags()));

        TagsConfig notice = config.getNoticeTagsConfig();
        assertEquals("AllowedNoticeTags 在第 7 列", Arrays.asList("n1", "n2"),
                new ArrayList<String>(notice.getAllowedTags()));
        assertEquals("HiddenNoticeTags 在第 8 列，空串 → 空集合", 0, notice.getHiddenTags().size());
        assertEquals("DenyNoticeTags 在第 9 列", Arrays.asList("nd"),
                new ArrayList<String>(notice.getDenyTags()));
    }

    @Test
    public void tagsSplitHandlesNullAndBlank() {
        assertEquals("null → 空集合", 0, TagsConfig.split(null).size());
        assertEquals("空串 → 空集合", 0, TagsConfig.split("").size());
        assertEquals("只有分隔符 → 空集合", 0, TagsConfig.split("###").size());
        assertEquals("两侧空白被裁掉", Arrays.asList("a", "b"),
                new ArrayList<String>(TagsConfig.split(" a # b ")));
    }

    @Test
    public void denyWinsOverAllowedAndDenyIsHidden() {
        TagsConfig tags = new TagsConfig(Arrays.asList("a", "b"), Arrays.asList("c"), Arrays.asList("b"));

        assertTrue("allowed 且未被 deny", tags.isAllowed("a"));
        assertFalse("deny 优先：同时出现在 allowed 与 deny 里算不可用", tags.isAllowed("b"));
        assertFalse("不在 allowed 里", tags.isAllowed("c"));
        assertTrue("hidden 里的算隐藏", tags.isHidden("c"));
        assertTrue("deny 里的也算隐藏", tags.isHidden("b"));
        assertFalse("allowed 且未 deny 的不隐藏", tags.isHidden("a"));
    }

    @Test
    public void tagsCollectionsAreImmutable() {
        TagsConfig tags = new TagsConfig(Arrays.asList("a"), Collections.<String>emptyList(), Collections.<String>emptyList());
        try {
            tags.getAllowedTags().add("b");
            fail("标签集合必须不可变：可变集合被某处 add 就变成\"配置在运行期漂移\"，且没有日志");
        } catch (UnsupportedOperationException expected) {
            // 预期
        }
    }

    @Test
    public void reloadRejectsShortRowsAndKeepsSnapshot() {
        FakeConfigRowSource source = sourceWith(null, Collections.singletonList(usingRow(1, "100", "1.0.0")));
        PackageStateConfigCache cache = new PackageStateConfigCache(source);
        cache.reload();

        source.setRows(Collections.singletonList(Arrays.asList("1", "100", "1.0.0")));
        try {
            cache.reload();
            fail("列数不足必须被拒绝：少于 10 列说明 SQL 与 fromRow 已经对不上");
        } catch (IllegalArgumentException expected) {
            assertTrue("异常消息要带类名与列数：" + expected.getMessage(),
                    expected.getMessage().contains("PackageStateConfig") && expected.getMessage().contains("10"));
        }
        assertNotNull("失败后旧快照必须保留", cache.getPackageStateConfig(1, "100", "1.0.0"));
        assertNotNull("失败原因要留痕", cache.lastReloadFailure());
    }

    @Test
    public void failedReloadKeepsPreviousSnapshot() {
        FakeConfigRowSource source = sourceWith(null, Collections.singletonList(usingRow(1, "100", "1.0.0")));
        PackageStateConfigCache cache = new PackageStateConfigCache(source);
        cache.reload();

        source.failWith(new IllegalStateException("库挂了"));
        try {
            cache.reload();
            fail("刷新失败必须向上抛");
        } catch (IllegalStateException expected) {
            assertEquals("库挂了", expected.getMessage());
        }
        assertEquals("旧快照保留", 1, cache.getAllPackStateConfigMap().size());

        source.failWith(null);
        source.setRows(Collections.singletonList(usingRow(2, "200", "2.0.0")));
        cache.reload();
        assertNull("成功之后清掉失败记录", cache.lastReloadFailure());
        assertEquals("整体替换：旧键消失", 1, cache.getAllPackStateConfigMap().size());
        assertNull(cache.getPackageStateConfig(1, "100", "1.0.0"));
    }

    @Test
    public void startReloadSchedulerReloadsBeforeScheduling() {
        List<String> events = new ArrayList<String>();
        FakeConfigRowSource source = sourceWith(events, Collections.singletonList(usingRow(1, "100", "1.0.0")));
        RecordingReloadScheduler scheduler = new RecordingReloadScheduler(events);
        PackageStateConfigCache cache = new PackageStateConfigCache(source);

        cache.startReloadScheduler(scheduler, 30);

        assertEquals("先 reload 再调度（理由同 CommonConfigCache）",
                Arrays.asList("query", "schedule"), events);
        assertEquals(Collections.singletonList(30L), scheduler.periods());
        assertNotNull(cache.getPackageStateConfig(1, "100", "1.0.0"));
    }

    @Test
    public void scheduledReloadSwallowsFailureAndStopIsIdempotent() {
        List<String> events = new ArrayList<String>();
        FakeConfigRowSource source = sourceWith(events, Collections.singletonList(usingRow(1, "100", "1.0.0")));
        RecordingReloadScheduler scheduler = new RecordingReloadScheduler(events);
        PackageStateConfigCache cache = new PackageStateConfigCache(source);
        cache.startReloadScheduler(scheduler, 30);

        source.failWith(new IllegalStateException("库挂了"));
        scheduler.runLastTask();
        assertEquals("周期任务吞异常，旧快照继续服务", 1, cache.getAllPackStateConfigMap().size());
        assertNotNull(cache.lastReloadFailure());

        cache.stopReloadScheduler();
        cache.stopReloadScheduler();
        assertEquals("stop 幂等：句柄只 cancel 一次", 1, scheduler.handle(0).cancelCount());
    }

    @Test
    public void getAllMapIsReadOnly() {
        PackageStateConfigCache cache = new PackageStateConfigCache(sourceWith(null,
                Collections.singletonList(usingRow(1, "100", "1.0.0"))));
        cache.reload();

        Map<String, PackageStateConfig> all = cache.getAllPackStateConfigMap();
        try {
            all.clear();
            fail("诊断出口必须是只读视图：能改就等于能从管理命令改到线上配置");
        } catch (UnsupportedOperationException expected) {
            // 预期
        }
    }

    @Test
    public void equalsComparesContentNotIdentity() {
        PackageStateConfig one = PackageStateConfig.fromRow(
                row(1, "100", "1.0.0", "a#b", "h", "d", "n", "", "", "1"));
        PackageStateConfig same = PackageStateConfig.fromRow(
                row(1, "100", "1.0.0", "a#b", "h", "d", "n", "", "", "1"));
        PackageStateConfig other = PackageStateConfig.fromRow(
                row(1, "100", "1.0.0", "a#b", "h", "d", "n", "", "", "0"));

        assertEquals("内容相同即相等（刷新后内容没变时调用方可以据此跳过重建）", one, same);
        assertEquals("相等对象哈希一致", one.hashCode(), same.hashCode());
        assertFalse("using 不同就是不相等", one.equals(other));
        assertTrue("toString 带主键，排障时能直接定位", one.toString().contains("1_100_1.0.0"));
    }

    /**
     * 轮数 / 失败数 —— 与 {@code CommonConfigCache} 同一口径（GM {@code print_info} 会读两边的状态串）。
     *
     * <p>敏感性：删掉 {@code reload()} 里的 {@code reloadCount.incrementAndGet()} → 这条红。
     */
    @Test
    public void reloadCountersTrackAttemptsAndFailures() {
        FakeConfigRowSource source = sourceWith(null,
                Collections.singletonList(usingRow(1, "100", "1.0.0")));
        PackageStateConfigCache cache = new PackageStateConfigCache(source);
        assertEquals(0L, cache.getReloadCount());
        assertEquals(0L, cache.getReloadFailureCount());

        cache.reload();
        assertEquals(1L, cache.getReloadCount());
        assertEquals(0L, cache.getReloadFailureCount());
        assertTrue("成功后要记结束时刻", cache.getLastReloadFinishedAtMS() > 0L);

        source.failWith(new IllegalStateException("boom"));
        try {
            cache.reload();
            fail("刷新失败必须抛");
        } catch (IllegalStateException expected) {
            // 预期
        }
        assertEquals("失败也算一轮", 2L, cache.getReloadCount());
        assertEquals(1L, cache.getReloadFailureCount());
        assertTrue("状态串要带最近失败类型：" + cache.status(),
                cache.status().contains("failures=1")
                        && cache.status().contains("lastFailure=IllegalStateException"));
    }
}
