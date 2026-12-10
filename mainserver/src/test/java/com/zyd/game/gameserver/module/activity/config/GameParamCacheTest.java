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
            values = ConfigParamMerger.merge(rows, List.of(), 0L);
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
}
