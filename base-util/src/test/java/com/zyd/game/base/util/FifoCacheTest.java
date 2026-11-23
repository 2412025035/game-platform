package com.zyd.game.base.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/**
 * {@link FifoCache} 的验收：<b>三条淘汰路径的原因必须分开</b>。
 *
 * <p>这是「离开缓存就必须销毁的对象」的唯一判据来源（离线用户缓存依赖它）：
 * 过期 / 容量挤出要销毁，显式 remove 不能销毁（调用方常常是先摘出来再复用）。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code put} 的挤出回调改成 {@link RemoveReason#MANUAL_REMOVE} →
 * {@link #weedOutReportsStrategyReason()} 红；把 {@code remove} 也回调 {@code EXPIRED} →
 * {@link #manualRemoveIsNotDestruction()} 红。
 */
public class FifoCacheTest {

    private static final class RecordingCallback implements RemoveCallback<String, String> {

        private final List<String> events = new ArrayList<String>();

        @Override
        public void onRemove(String key, String value, RemoveReason reason) {
            events.add(key + ":" + reason);
        }
    }

    @Test
    public void evictsOldestWhenFull() {
        FifoCache<String, String> cache = new FifoCache<String, String>(2);
        cache.put("a", "1");
        cache.put("b", "2");
        cache.put("c", "3");
        assertNull("最老的 a 应被挤出", cache.get("a"));
        assertEquals("2", cache.get("b"));
        assertEquals("3", cache.get("c"));
        assertEquals(2, cache.size());
    }

    @Test
    public void weedOutReportsStrategyReason() {
        FifoCache<String, String> cache = new FifoCache<String, String>(1);
        RecordingCallback callback = new RecordingCallback();
        cache.setRemoveCallback(callback);
        cache.put("a", "1");
        cache.put("b", "2");
        assertEquals(1, callback.events.size());
        assertEquals("a:STRATEGY_WEED_OUT", callback.events.get(0));
    }

    @Test
    public void manualRemoveIsNotDestruction() {
        FifoCache<String, String> cache = new FifoCache<String, String>(8);
        RecordingCallback callback = new RecordingCallback();
        cache.setRemoveCallback(callback);
        cache.put("a", "1");
        cache.remove("a");
        assertEquals(1, callback.events.size());
        assertEquals("a:MANUAL_REMOVE", callback.events.get(0));
    }

    @Test
    public void expiredEntryIsRemovedOnReadAndPruned() {
        FifoCache<String, String> cache = new FifoCache<String, String>(8);
        RecordingCallback callback = new RecordingCallback();
        cache.setRemoveCallback(callback);
        cache.put("a", "1", 1L);
        try {
            Thread.sleep(5L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertNull("过期项读不到", cache.get("a"));
        assertEquals("a:EXPIRED", callback.events.get(0));

        cache.put("b", "2", 1L);
        try {
            Thread.sleep(5L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertEquals(1, cache.prune());
        assertTrue(cache.isEmpty());
    }

    @Test
    public void overwriteDoesNotEvictOrNotify() {
        FifoCache<String, String> cache = new FifoCache<String, String>(1);
        RecordingCallback callback = new RecordingCallback();
        cache.setRemoveCallback(callback);
        cache.put("a", "1");
        cache.put("a", "2");
        assertEquals(0, callback.events.size());
        assertEquals("2", cache.get("a"));
    }
}
