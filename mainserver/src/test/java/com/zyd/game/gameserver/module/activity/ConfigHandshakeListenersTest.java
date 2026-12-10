package com.zyd.game.gameserver.module.activity;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.Test;

import com.zyd.game.gameserver.module.activity.config.GameplayConfigCache;
import com.zyd.game.misc.gameplayconfig.GameplayConfigStore;
import com.zyd.game.misc.gameplayconfig.GameplayConfigVersion;
import com.zyd.game.protobuf.support.Message;

/**
 * 客户端配置握手的四条比对规则（{@link ConfigHandshakeListeners#compare}）。
 *
 * <h2>为什么这四条必须有用例</h2>
 * 它们的失效表现都是「服务端日志一切正常，客户端却拿错了内容」：
 * <ul>
 *   <li>版本相同却下发 → 每次握手白传一整族（族大时就是带宽与首包延迟）；</li>
 *   <li>版本不同却不下发 → 客户端永远停在旧配置（<b>热更链路的终点断了</b>）；</li>
 *   <li>服务端删掉一族却不通知 → 客户端永远带着一份「服务端已经没有」的配置；</li>
 *   <li>客户端没报就不下发 → 新增一族时，老客户端永远收不到它。</li>
 * </ul>
 *
 * <p>用假 store，所以不需要库（真实库的语义在 {@code JdbcGameplayConfigStoreTest} 里）。
 * 这里只调纯函数 {@code compare}，不建 {@code ServerContext}、不发网络包。
 */
public class ConfigHandshakeListenersTest {

    /** 规则 1：客户端报了、服务端有、版本相同 → 进 consistent，不下发内容。 */
    @Test
    public void sameVersionIsConsistentAndNothingIsSent() {
        FakeStore store = new FakeStore();
        store.publish("reward", 3L, Map.of("reward.daily", "100"));
        GameplayConfigCache cache = loaded(store);

        ConfigHandshakeListeners.HandshakeResult result =
                ConfigHandshakeListeners.compare(cache, Map.of("reward", 3L));

        assertEquals(1, result.consistent().size());
        assertEquals(0, result.payloads().size());
        Message entry = result.consistent().get(0);
        assertEquals("reward", entry.getString("family"));
        assertEquals(3L, entry.getLong("version"));
        assertEquals("一致的族不该白读一次库", 0L, store.lastRequestedVersion);
        assertEquals("families=1 consistent=1 payloads=0", result.summary());
    }

    /** 规则 2：版本不同 → 整族下发当前版本（版本号与内容同源）。 */
    @Test
    public void differentVersionSendsTheWholeFamilyAtServerVersion() {
        FakeStore store = new FakeStore();
        store.publish("reward", 4L, Map.of("reward.daily", "180", "reward.weekly", "700"));
        GameplayConfigCache cache = loaded(store);

        ConfigHandshakeListeners.HandshakeResult result =
                ConfigHandshakeListeners.compare(cache, Map.of("reward", 2L));

        assertEquals(0, result.consistent().size());
        assertEquals(1, result.payloads().size());
        Message payload = result.payloads().get(0);
        assertEquals("reward", payload.getString("family"));
        assertEquals("下发的版本号必须是服务端当前版本，不是客户端报的那个", 4L, payload.getLong("version"));
        assertEquals(2, payload.getList("entries").size());
        assertEquals("必须按下发出去的那个版本号读内容（先取版本再读是两次读取，中间可能正好发布）",
                4L, store.lastRequestedVersion);
    }

    /** 规则 3：客户端报了、服务端没有这一族 → version=0 的空内容（让客户端清缓存）。 */
    @Test
    public void familyMissingOnServerIsSentAsVersionZeroEmpty() {
        FakeStore store = new FakeStore();
        store.publish("reward", 1L, Map.of("reward.daily", "100"));
        GameplayConfigCache cache = loaded(store);

        ConfigHandshakeListeners.HandshakeResult result =
                ConfigHandshakeListeners.compare(cache, Map.of("ghost", 9L, "reward", 1L));

        assertEquals("reward 版本一致，只有 ghost 需要下发", 1, result.consistent().size());
        assertEquals(1, result.payloads().size());
        Message payload = result.payloads().get(0);
        assertEquals("ghost", payload.getString("family"));
        assertEquals("version=0 的含义是「服务端没有这一族，清掉本地缓存」", 0L, payload.getLong("version"));
        assertTrue("空内容也要带 entries 字段（repeated 允许为空，但语义上必须明确）",
                payload.getList("entries").isEmpty());
    }

    /** 规则 4：客户端没报、服务端有 → 也下发（新加一族时老客户端才收得到）。 */
    @Test
    public void familyUnknownToClientIsSent() {
        FakeStore store = new FakeStore();
        store.publish("newbie", 1L, Map.of("k", "v"));
        GameplayConfigCache cache = loaded(store);

        ConfigHandshakeListeners.HandshakeResult result =
                ConfigHandshakeListeners.compare(cache, Map.of());

        assertEquals(0, result.consistent().size());
        assertEquals(1, result.payloads().size());
        assertEquals("newbie", result.payloads().get(0).getString("family"));
        assertEquals(1L, result.payloads().get(0).getLong("version"));
    }

    /** 客户端什么都没报、服务端也什么都没有 → 两边都空，但仍然回包（不是「异常」）。 */
    @Test
    public void bothSidesEmptyYieldsEmptyResponse() {
        GameplayConfigCache cache = loaded(new FakeStore());

        ConfigHandshakeListeners.HandshakeResult result =
                ConfigHandshakeListeners.compare(cache, Map.of());

        assertEquals(0, result.families());
        assertEquals(0, result.consistent().size());
        assertEquals(0, result.payloads().size());
        assertEquals("families=0 consistent=0 payloads=0", result.summary());
    }

    /** 上行解析：空族名跳过；同一族重复上报时以后一个为准（客户端不该重复报，但别因此崩）。 */
    @Test
    public void requestParsingSkipsBlankFamiliesAndKeepsTheLastReport() {
        Message request = Message.create();
        request.putList("entries", List.of(
                versionEntry("reward", 2L),
                versionEntry("", 5L),
                versionEntry("reward", 7L)));

        Map<String, Long> parsed = ConfigHandshakeListeners.readClientVersions(request);

        assertEquals(1, parsed.size());
        assertEquals(7L, parsed.get("reward").longValue());
    }

    /** 没有 entries 字段（客户端什么都没报）时返回空表，不是 NPE。 */
    @Test
    public void requestWithoutEntriesYieldsEmptyMap() {
        assertTrue(ConfigHandshakeListeners.readClientVersions(Message.create()).isEmpty());
    }

    // ------------------------------------------------------------------ 测试样例

    private static Message versionEntry(String family, long version) {
        Message entry = Message.create();
        entry.putString("family", family);
        entry.putLong("version", version);
        return entry;
    }

    private static GameplayConfigCache loaded(FakeStore store) {
        GameplayConfigCache cache = new GameplayConfigCache(store);
        cache.reload();
        return cache;
    }

    /**
     * 可编排的假 store：{@link #publish} 换掉某族的版本与内容；内容按版本号记，
     * 所以「按版本读」这条能被直接观察（{@link #lastRequestedVersion}）。
     */
    private static final class FakeStore implements GameplayConfigStore {

        private final Map<String, GameplayConfigVersion> versions = new LinkedHashMap<String, GameplayConfigVersion>();

        private final Map<Long, Map<String, String>> contentByVersion = new LinkedHashMap<Long, Map<String, String>>();

        private long lastRequestedVersion;

        void publish(String family, long version, Map<String, String> content) {
            versions.put(family, new GameplayConfigVersion(family, version, "digest-" + version,
                    content.size(), "gm", "", 1_795_000_000_000L));
            contentByVersion.put(version, content);
        }

        @Override
        public List<GameplayConfigVersion> versions() {
            return List.copyOf(versions.values());
        }

        @Override
        public Optional<GameplayConfigVersion> version(String family) {
            return Optional.ofNullable(versions.get(family));
        }

        @Override
        public Map<String, String> content(String family, long version) {
            lastRequestedVersion = version;
            return contentByVersion.getOrDefault(version, Map.of());
        }

        @Override
        public Map<String, String> currentContent(String family) {
            throw new UnsupportedOperationException("缓存层不该调它：它自己按版本读，见 content(String, long)");
        }
    }
}
