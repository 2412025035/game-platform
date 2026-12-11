package com.zyd.game.gameserver.module.activity.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import com.zyd.game.misc.configparam.ConfigParamBase;
import com.zyd.game.misc.configparam.ConfigParamMerger;
import com.zyd.game.misc.configparam.ConfigParamStore;
import com.zyd.game.misc.configparam.ConfigParamValue;

/**
 * {@link GameParamCache} 的语义：<b>换快照 / 失败保留旧版 / 状态里能看到失败</b>。
 *
 * <h2>为什么这三条必须有用例</h2>
 * <ul>
 *   <li>刷新失败时把快照清空 → 所有参数突然回到默认值，而玩法行为随之变化（库抖一下，玩法就变）；</li>
 *   <li>失败不计数 → {@code reload_config} 回「成功」，而参数其实没刷上；</li>
 *   <li>状态里没有 {@code rounds} → 分不清「没配参数」与「配了但一次都没加载成功」。</li>
 * </ul>
 *
 * <p>用假 store，所以不需要库。
 */
public class GameParamCacheTest {

    /** 可切换成功/失败的假读取侧。 */
    private static final class FakeStore implements ConfigParamStore {

        private final java.util.Map<String, String> base = new java.util.LinkedHashMap<String, String>();

        private List<ConfigParamValue> values = new ArrayList<ConfigParamValue>();

        private RuntimeException failure;

        @Override
        public List<ConfigParamValue> all() {
            if (failure != null) {
                throw failure;
            }
            return values;
        }

        /** 追加/覆盖一条 base 值（模拟导出流程往库里写）。 */
        void set(String table, String key, String value) {
            base.put(table + "|" + key, value);
            List<ConfigParamBase> rows = new ArrayList<ConfigParamBase>();
            for (java.util.Map.Entry<String, String> entry : base.entrySet()) {
                String[] parts = entry.getKey().split("\\|", 2);
                rows.add(new ConfigParamBase(parts[0], parts[1], entry.getValue()));
            }
            values = ConfigParamMerger.merge(rows, List.of());
        }
    }

    @Test
    public void reloadReplacesTheWholeSnapshot() {
        FakeStore store = new FakeStore();
        store.set("activity", "openCost", "200");
        GameParamCache cache = new GameParamCache(store, "dev");

        assertEquals(0, cache.snapshot().size());
        assertEquals("首次刷新读到的键数", 1, cache.reload());
        assertEquals(200, cache.snapshot().intValue("activity", "openCost", -1));

        store.set("activity", "dropRate", "0.05");
        cache.reload();
        assertEquals("整份换掉（不是合并进旧快照）", 2, cache.snapshot().size());
        assertEquals(2, cache.reloadCount());
    }

    @Test
    public void failedReloadKeepsThePreviousSnapshot() {
        FakeStore store = new FakeStore();
        store.set("activity", "openCost", "200");
        GameParamCache cache = new GameParamCache(store, "dev");
        cache.reload();

        store.failure = new IllegalStateException("库连不上");
        try {
            cache.reload();
            fail("刷新失败必须向上抛（调用方据此回 EXECUTE_FAIL，而不是回「刷新成功」）");
        } catch (IllegalStateException expected) {
            assertEquals("库连不上", expected.getMessage());
        }

        assertEquals("失败不清空快照：玩法不该因为一次库抖动就换行为",
                200, cache.snapshot().intValue("activity", "openCost", -1));
        assertEquals(1, cache.reloadCount());
        assertEquals(1, cache.reloadFailureCount());
        assertTrue(cache.status().contains("lastFailure=库连不上"));
    }

    @Test
    public void statusCarriesEnvRoundsAndFailures() {
        FakeStore store = new FakeStore();
        store.set("activity", "openCost", "200");
        GameParamCache cache = new GameParamCache(store, "prod");
        cache.reload();

        String status = cache.status();
        assertTrue("环境必须出现在状态里（否则看不出读的是哪个环境）：" + status, status.contains("env=prod"));
        assertTrue(status.contains("keys=1"));
        assertTrue(status.contains("rounds=1"));
        assertTrue(status.contains("failures=0"));
    }

    @Test
    public void emptyStoreIsNotAnError() {
        GameParamCache cache = new GameParamCache(new FakeStore(), "dev");

        assertEquals("没有参数不是失败：所有键走默认值", 0, cache.reload());
        assertEquals(1, cache.reloadCount());
        assertEquals(0, cache.reloadFailureCount());
    }

    /** 版本号可改的假版本行。 */
    private static final class FakeVersion {
        long version;
        RuntimeException failure;
        int reads;

        void set(long value) {
            version = value;
        }

        long getAsLong() {
            reads++;
            if (failure != null) {
                throw failure;
            }
            return version;
        }
    }

    @Test
    public void reloadIfChangedSkipsTheFullReadWhenVersionIsUnchanged() {
        FakeStore store = new FakeStore();
        store.set("activity", "openCost", "200");
        FakeVersion version = new FakeVersion();
        GameParamCache cache = new GameParamCache(store, "dev", version::getAsLong);

        assertEquals("首次按版本刷新必须真的拉一次（否则所有键都是默认值）", 1, cache.reloadIfChanged());
        assertEquals(1, cache.reloadCount());
        assertEquals(0, cache.skippedRounds());

        assertEquals("版本没变：返回当前快照的键数，不拉全表", 1, cache.reloadIfChanged());
        assertEquals("没拉全表就不算一轮刷新（否则 rounds 会把「跳过」说成「刷新过」）", 1, cache.reloadCount());
        assertEquals(1, cache.skippedRounds());
        assertEquals("跳过时也要读版本号，否则下次不知道变没变", 2, version.reads);
        assertEquals(0, cache.loadedVersion());

        store.set("activity", "dropRate", "0.05");
        version.version = 7;
        assertEquals("版本变了就必须整份换掉", 2, cache.reloadIfChanged());
        assertEquals(2, cache.reloadCount());
        assertEquals(7, cache.loadedVersion());
        assertEquals("0.05", cache.snapshot().text("activity", "dropRate").orElse(""));
    }

    @Test
    public void forcedReloadIgnoresTheVersion() {
        FakeStore store = new FakeStore();
        store.set("activity", "openCost", "200");
        FakeVersion version = new FakeVersion();
        GameParamCache cache = new GameParamCache(store, "dev", version::getAsLong);
        cache.reloadIfChanged();

        store.set("activity", "openCost", "300");
        assertEquals("GM 一键发布后要的是「现在就读」，不能因为版本号没变就跳过",
                1, cache.reload());
        assertEquals(300, cache.snapshot().intValue("activity", "openCost", -1));
    }

    @Test
    public void versionReadFailureIsCountedAsAFailure() {
        FakeStore store = new FakeStore();
        store.set("activity", "openCost", "200");
        FakeVersion version = new FakeVersion();
        GameParamCache cache = new GameParamCache(store, "dev", version::getAsLong);
        cache.reloadIfChanged();

        version.failure = new IllegalStateException("读版本失败");
        try {
            cache.reloadIfChanged();
            fail("读版本失败必须向上抛：这一轮什么都没读到，不能回「刷新成功」");
        } catch (IllegalStateException expected) {
            assertEquals("读版本失败", expected.getMessage());
        }
        assertEquals(1, cache.reloadFailureCount());
        assertTrue(cache.status().contains("lastFailure=读版本失败"));
        assertEquals("失败不清空快照", 200, cache.snapshot().intValue("activity", "openCost", -1));
    }

    @Test
    public void withoutVersionRowEveryRoundReadsEverything() {
        FakeStore store = new FakeStore();
        store.set("activity", "openCost", "200");
        GameParamCache cache = new GameParamCache(store, "dev");

        cache.reloadIfChanged();
        cache.reloadIfChanged();
        assertEquals("没有版本行时退化为每次都拉全表（迁移期旧表不能永久停在第一版）", 2, cache.reloadCount());
        assertEquals(0, cache.skippedRounds());
        assertEquals(-1, cache.loadedVersion());
    }

    @Test
    public void onLoadedRunsAfterEachSuccessfulLoadButNotWhenSkipped() {
        FakeStore store = new FakeStore();
        store.set("activity", "openCost", "200");
        FakeVersion version = new FakeVersion();
        int[] calls = {0};
        GameParamCache cache = new GameParamCache(store, "dev", version::getAsLong, () -> calls[0]++);

        cache.reload();
        assertEquals("首次加载后回调一次", 1, calls[0]);

        version.set(version.getAsLong() + 1);
        cache.reloadIfChanged();
        assertEquals("版本变了、真的重读后回调", 2, calls[0]);

        cache.reloadIfChanged();
        assertEquals("版本没变、跳过全表的轮不回调", 2, calls[0]);
    }

    @Test
    public void failingOnLoadedDoesNotBreakTheSnapshot() {
        FakeStore store = new FakeStore();
        store.set("activity", "openCost", "200");
        GameParamCache cache = new GameParamCache(store, "dev", null, () -> {
            throw new IllegalStateException("桥坏了");
        });

        assertEquals(1, cache.reload());
        assertEquals("回调失败不影响本次快照", 200, cache.snapshot().intValue("activity", "openCost", -1));
        assertTrue(cache.status().contains("onLoaded"));
    }
}
