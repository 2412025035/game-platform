package com.zyd.game.gameserver.module.activity.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.Test;

import com.zyd.game.misc.appconfig.AppConfigEntry;
import com.zyd.game.misc.appconfig.AppConfigStore;
import com.zyd.game.misc.configparam.ConfigParamValue;

/**
 * {@link AppConfigParamStore} 的映射语义：<b>只取 BIZ、group 当表名、没有覆盖层</b>。
 *
 * <h2>为什么这三条必须有用例</h2>
 * <ul>
 *   <li><b>只取 BIZ</b>：ENV 项（{@code DEBUG}、慢查询阈值）混进这份 30 秒刷新的快照，
 *       就等于告诉读它的人「它也热更了」—— 而 ENV 其实要重启才生效，那是假热更；</li>
 *   <li><b>group 当表名</b>：业务读法是 {@code intValue("item", "flushIntervalMs", 1000)}，
 *       映射错了表现是「所有键都回默认值」，不报错；</li>
 *   <li><b>没有覆盖层</b>：上一个设计是 {@code override ?? base}，现在只有一层；
 *       这里的 {@code override} 必须是 {@code null}，否则 {@code ConfigParamValue} 的
 *       「生效值」会去找一个永远不存在的来源。</li>
 * </ul>
 *
 * <p>用假 store，不需要库。
 */
public class AppConfigParamStoreTest {

    /** 只按 Scope 过滤的假读取侧；不验 SQL。 */
    private static final class FakeAppConfigStore implements AppConfigStore {

        private final List<AppConfigEntry> entries = new ArrayList<AppConfigEntry>();

        private long version;

        void add(AppConfigEntry.Scope scope, String group, String key, String value) {
            entries.add(new AppConfigEntry("dev", scope, group, key, value,
                    AppConfigEntry.ValueType.STRING, false, "tester", "用例", 1L, version));
        }

        @Override
        public List<AppConfigEntry> all() {
            return entries;
        }

        @Override
        public Optional<AppConfigEntry> value(AppConfigEntry.Scope scope, String group, String key) {
            for (AppConfigEntry entry : entries) {
                if (entry.scope() == scope && entry.group().equals(group) && entry.key().equals(key)) {
                    return Optional.of(entry);
                }
            }
            return Optional.empty();
        }

        @Override
        public long version() {
            return version;
        }
    }

    @Test
    public void onlyBizEntriesAreVisibleAsOperationalParams() {
        FakeAppConfigStore store = new FakeAppConfigStore();
        store.add(AppConfigEntry.Scope.BIZ, "item", "flushIntervalMs", "3000");
        store.add(AppConfigEntry.Scope.ENV, "log", "debug", "true");

        List<ConfigParamValue> values = new AppConfigParamStore(store).all();

        assertEquals(1, values.size());
        assertEquals("item", values.get(0).table());
        assertEquals("flushIntervalMs", values.get(0).key());
        assertEquals("3000", values.get(0).effectiveValue());
    }

    @Test
    public void globalEntriesGetADocumentedGroupName() {
        FakeAppConfigStore store = new FakeAppConfigStore();
        store.add(AppConfigEntry.Scope.BIZ, "activity", "openCost", "200");
        store.add(AppConfigEntry.Scope.BIZ, "", "globalSwitch", "on");

        GameParams params = GameParams.of(new AppConfigParamStore(store).all(), 1L);

        assertEquals("改表名不该让业务读法失效", 200, params.intValue("activity", "openCost", -1));
        assertEquals("空 group 的 BIZ 项在读法里叫 global（表名不能为空，见 AppConfigParamStore 的说明）",
                "on", params.textOrDefault(AppConfigParamStore.GLOBAL_GROUP, "globalSwitch", "missing"));
    }

    @Test
    public void thereIsNoOverrideLayerAnyMore() {
        FakeAppConfigStore store = new FakeAppConfigStore();
        store.add(AppConfigEntry.Scope.BIZ, "item", "flushIntervalMs", "3000");

        ConfigParamValue value = new AppConfigParamStore(store).all().get(0);

        assertNull("单层表没有覆盖，override 必须是 null（留着会让「生效值」去追一个不存在的来源）",
                value.override());
        assertEquals("3000", value.effectiveValue());
    }

    @Test
    public void versionIsForwardedSoTheCacheCanSkipFullReads() {
        FakeAppConfigStore store = new FakeAppConfigStore();
        store.version = 42L;

        assertEquals(42L, new AppConfigParamStore(store).version());
    }
}
