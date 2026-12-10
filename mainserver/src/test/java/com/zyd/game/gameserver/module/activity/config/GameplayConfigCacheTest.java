package com.zyd.game.gameserver.module.activity.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.Test;

import com.zyd.game.misc.gameplayconfig.GameplayConfigStore;
import com.zyd.game.misc.gameplayconfig.GameplayConfigVersion;

/**
 * {@link GameplayConfigCache} 的语义：<b>换快照 / 失败保留旧版 / 内容按版本读</b>。
 *
 * <h2>为什么这三条必须有用例</h2>
 * 它们都是「不报错但读错」的形状：
 * <ul>
 *   <li>刷新失败时把快照清空 → 客户端会看到「所有族都没版本」，于是全部重新拉一遍；</li>
 *   <li>失败不计数 → {@code reload_config} 回「成功」，而玩法配置其实没刷上；</li>
 *   <li>内容不按版本读 → 两次读之间正好发布，就会拿到「新版本的部分行」这种半份内容。</li>
 * </ul>
 *
 * <p>用假 store，所以不需要库（真实库的语义在 {@code JdbcGameplayConfigStoreTest} 里）。
 */
public class GameplayConfigCacheTest {

    @Test
    public void reloadReplacesTheWholeSnapshot() {
        FakeStore store = new FakeStore();
        store.versions = List.of(version("reward", 1L), version("drop", 3L));
        GameplayConfigCache cache = new GameplayConfigCache(store);

        assertEquals("首次刷新读到的族数", 2, cache.reload());
        assertEquals(1L, cache.version("reward").orElseThrow().version());
        assertEquals(3L, cache.version("drop").orElseThrow().version());
        assertTrue("没发布过的族要返回空，而不是 version=0 的记录", cache.version("no_such").isEmpty());

        store.versions = List.of(version("reward", 2L));
        cache.reload();
        assertEquals("整份换掉：drop 不再出现在快照里", 1, cache.versions().size());
        assertEquals(2L, cache.version("reward").orElseThrow().version());
        assertEquals("轮数要计数", 2L, cache.reloadCount());
    }

    @Test
    public void reloadFailureKeepsThePreviousSnapshot() {
        FakeStore store = new FakeStore();
        store.versions = List.of(version("reward", 5L));
        GameplayConfigCache cache = new GameplayConfigCache(store);
        cache.reload();

        store.failure = new IllegalStateException("Table 'platform_config.gameplay_config_version' doesn't exist");
        try {
            cache.reload();
            fail("读库失败必须抛出：静默吞掉会让 reload_config 回「成功」，而玩法配置其实没刷上");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("gameplay_config_version"));
        }

        assertEquals("失败必须保留上一版快照（清空会让所有客户端白拉一遍）",
                5L, cache.version("reward").orElseThrow().version());
        assertEquals(1L, cache.reloadCount());
        assertEquals(1L, cache.reloadFailureCount());
        assertTrue("最近一次原因要留下：" + cache.status(),
                cache.status().contains("lastFailure=") && cache.status().contains("doesn't exist"));
    }

    @Test
    public void contentIsReadByTheVersionInTheSnapshot() {
        FakeStore store = new FakeStore();
        store.versions = List.of(version("reward", 7L));
        store.content = Map.of("a", "1");
        GameplayConfigCache cache = new GameplayConfigCache(store);
        cache.reload();

        assertEquals(Map.of("a", "1"), cache.content("reward"));
        assertEquals("必须按快照里的版本号去读（两次读之间可能正好有一次发布）", 7L, store.lastRequestedVersion);
    }

    @Test
    public void contentOfUnknownFamilyIsEmptyAndDoesNotHitTheStore() {
        FakeStore store = new FakeStore();
        store.versions = List.of();
        GameplayConfigCache cache = new GameplayConfigCache(store);
        cache.reload();

        assertTrue(cache.content("no_such").isEmpty());
        assertEquals("没这一族时不要白读一次库", 0L, store.lastRequestedVersion);
    }

    @Test
    public void statusShowsZeroFailuresBeforeAnyFailure() {
        FakeStore store = new FakeStore();
        store.versions = List.of(version("reward", 1L));
        GameplayConfigCache cache = new GameplayConfigCache(store);
        cache.reload();

        assertFalse("没失败过就不该出现 lastFailure（否则像是「一直在失败」）",
                cache.status().contains("lastFailure="));
        assertTrue(cache.status().startsWith("families=1 rounds=1 failures=0"));
    }

    /**
     * {@link GameplayConfigCache#snapshot(String)}：版本号与内容<b>必须来自同一次读取</b>。
     *
     * <p>它是客户端握手的下发口径。若调用方自己先 {@code version()} 再 {@code content()}，
     * 两次之间正好发布一次，就会把<b>新内容标成旧版本号</b> —— 客户端按版本号缓存，
     * 标错的表现是「它以为自己是最新的，永远不再拉」，而服务端日志一切正常。
     */
    @Test
    public void snapshotReturnsVersionAndContentOfTheSameVersion() {
        FakeStore store = new FakeStore();
        store.versions = List.of(version("reward", 7L));
        store.content = Map.of("reward.daily", "180");
        GameplayConfigCache cache = new GameplayConfigCache(store);
        cache.reload();

        GameplayConfigCache.ContentSnapshot snapshot = cache.snapshot("reward").orElseThrow();

        assertEquals(7L, snapshot.version());
        assertEquals(Map.of("reward.daily", "180"), snapshot.entries());
        assertEquals("内容必须按快照里的那个版本号去读", 7L, store.lastRequestedVersion);
    }

    @Test
    public void snapshotOfUnknownFamilyIsEmptyAndDoesNotHitTheStore() {
        FakeStore store = new FakeStore();
        store.versions = List.of();
        GameplayConfigCache cache = new GameplayConfigCache(store);
        cache.reload();

        assertTrue(cache.snapshot("no_such").isEmpty());
        assertEquals("没这一族时不要白读一次库", 0L, store.lastRequestedVersion);
    }

    /** version=0 的含义是「从未发布」，不是「版本 0 的内容」—— 握手时不能把它当成一份可下发的配置。 */
    @Test
    public void snapshotOfUnpublishedFamilyIsEmpty() {
        FakeStore store = new FakeStore();
        store.versions = List.of(version("reward", 0L));
        GameplayConfigCache cache = new GameplayConfigCache(store);
        cache.reload();

        assertTrue("version=0 是「从未发布」：快照为空，握手按「服务端没有这一族」处理",
                cache.snapshot("reward").isEmpty());
        assertEquals(0L, store.lastRequestedVersion);
    }

    // ------------------------------------------------------------------ 测试样例

    private static GameplayConfigVersion version(String family, long version) {
        return new GameplayConfigVersion(family, version, "digest-" + version, 2, "gm", "", 1_795_000_000_000L);
    }

    /** 可编排的假 store：{@link #failure} 非空时 {@link #versions()} 抛它。 */
    private static final class FakeStore implements GameplayConfigStore {

        private List<GameplayConfigVersion> versions = List.of();

        private Map<String, String> content = new LinkedHashMap<String, String>();

        private RuntimeException failure;

        private long lastRequestedVersion;

        @Override
        public List<GameplayConfigVersion> versions() {
            if (failure != null) {
                throw failure;
            }
            return versions;
        }

        @Override
        public Optional<GameplayConfigVersion> version(String family) {
            for (GameplayConfigVersion candidate : versions) {
                if (candidate.family().equals(family)) {
                    return Optional.of(candidate);
                }
            }
            return Optional.empty();
        }

        @Override
        public Map<String, String> content(String family, long version) {
            lastRequestedVersion = version;
            return content;
        }

        @Override
        public Map<String, String> currentContent(String family) {
            throw new UnsupportedOperationException("缓存层不该调它：它自己按版本读，见 content(String, long)");
        }
    }
}
