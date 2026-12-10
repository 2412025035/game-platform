package com.zyd.game.gm.appconfig;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.zyd.game.misc.appconfig.AppConfigEntry;
import com.zyd.game.misc.appconfig.AppConfigStore;
import com.zyd.game.misc.appconfig.AppConfigWriter;

/**
 * {@link GmAppConfigService} 的用例：白名单、类型校验、ENV/BIZ 的「要不要重启」、删不存在的键。
 *
 * <p>这里最值钱的一条是 {@code bizKeyIsNeverMarkedRestartRequired}：
 * BIZ 的键改了本来就能热更，却标「要重启」，会让人去重启一台不需要重启的服 ——
 * 而「重启」在这个工程里是有代价的动作（在线玩家掉线）。
 */
class GmAppConfigServiceTest {

    private static final long NOW = 1_790_000_000_000L;

    private final FakeConfig fake = new FakeConfig();

    private static GmAppConfigProperties props(String... writable) {
        return new GmAppConfigProperties(true, "dev", null, List.of(writable));
    }

    private GmAppConfigService service(String... writable) {
        return new GmAppConfigService(fake, fake, props(writable));
    }

    @Test
    void putOutsideWhitelistIsRejectedAndNothingIsWritten() {
        GmAppConfigService service = service("BIZ/item.other");

        GmAppConfigNotAllowedException error = assertThrows(GmAppConfigNotAllowedException.class,
                () -> service.put("alice", "BIZ", "item", "flushIntervalMs", "1200", "LONG", false, ""));

        assertTrue(error.getMessage().contains("不在可改白名单里"), error.getMessage());
        assertTrue(error.getMessage().contains("BIZ/item.other"),
                "拒绝时要把允许改哪些告诉调用方：" + error.getMessage());
        assertEquals(0, fake.putCalls, "被拒的请求一个字节都不该写");
    }

    @Test
    void emptyWhitelistRejectsEverything() {
        GmAppConfigService service = service();

        assertThrows(GmAppConfigNotAllowedException.class,
                () -> service.put("alice", "BIZ", "item", "a", "1", "INT", false, ""));
        assertEquals(0, fake.putCalls, "白名单为空 = 一个都不许改（默认安全）");
    }

    @Test
    void putReturnsWhatIsActuallyInTheStore() {
        GmAppConfigService service = service("BIZ/item.flushIntervalMs");

        GmAppConfigView view = service.put("alice", "BIZ", "item", "flushIntervalMs",
                "1200", "LONG", false, "调刷库节奏");

        assertEquals("1200", view.value());
        assertEquals("LONG", view.type());
        assertEquals("alice", view.updatedBy(), "操作员必须来自认证会话");
        assertEquals("调刷库节奏", view.reason());
        assertFalse(view.restartRequired(), "BIZ 的键改完就生效，不该标重启");
        assertTrue(view.writable());
    }

    @Test
    void bizKeyIsNeverMarkedRestartRequired() {
        // BIZ 改了本来就能热更；标「要重启」会让运维去重启一台不需要重启的服。
        GmAppConfigService service = service("BIZ/item.a");

        GmAppConfigView view = service.put("alice", "BIZ", "item", "a", "1", "INT", true, "");

        assertFalse(view.restartRequired(), "BIZ 传 restartRequired=true 也要被忽略");
    }

    @Test
    void envKeyKeepsRestartRequired() {
        GmAppConfigService service = service("ENV/debug.enabled");

        GmAppConfigView view = service.put("alice", "ENV", "debug", "enabled", "true", "BOOL", true, "");

        assertTrue(view.restartRequired(), "ENV 的键可以是「改了要重启」，页面必须显示这一条");
    }

    @Test
    void invalidValueForTypeIsRejectedBeforeWriting() {
        GmAppConfigService service = service("ENV/debug.enabled");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.put("alice", "ENV", "debug", "enabled", "tru", "BOOL", true, ""));

        assertTrue(error.getMessage().contains("BOOL"), error.getMessage());
        assertEquals(0, fake.putCalls, "值不符合类型时不能落库（否则 parseBoolean 会静默变 false）");
    }

    @Test
    void unknownScopeOrTypeIsRejected() {
        GmAppConfigService service = service("BIZ/item.a");

        assertThrows(IllegalArgumentException.class,
                () -> service.put("alice", "SYSTEM", "item", "a", "1", "INT", false, ""));
        assertThrows(IllegalArgumentException.class,
                () -> service.put("alice", "BIZ", "item", "a", "1", "FLOAT", false, ""));
        assertEquals(0, fake.putCalls);
    }

    @Test
    void deleteReturnsWhatWasThereAndAllowsKeysOutsideWhitelist() {
        // 键被从白名单移除后，若禁止删除，等于让那条旧值永远生效 —— 最坏的结果。
        fake.put("dev", AppConfigEntry.Scope.BIZ, "item", "a", "1",
                AppConfigEntry.ValueType.INT, false, "bob", "旧值");
        GmAppConfigService service = service();

        GmAppConfigView view = service.delete("alice", "BIZ", "item", "a", "下线");

        assertEquals("1", view.value(), "删除要回删除之前的值，页面才能显示「删掉了什么」");
        assertEquals("bob", view.updatedBy());
        assertFalse(fake.exists(AppConfigEntry.Scope.BIZ, "item", "a"));
    }

    @Test
    void deleteMissingKeyIsReported() {
        GmAppConfigService service = service();

        assertThrows(GmAppConfigNotFound.class,
                () -> service.delete("alice", "BIZ", "item", "nope", ""));
        assertEquals(0, fake.deleteCalls, "没有值可删时不该发出删除");
    }

    @Test
    void listFiltersByScopeAndGroup() {
        fake.put("dev", AppConfigEntry.Scope.ENV, "debug", "level", "INFO",
                AppConfigEntry.ValueType.STRING, true, "bob", "");
        fake.put("dev", AppConfigEntry.Scope.BIZ, "item", "a", "1",
                AppConfigEntry.ValueType.INT, false, "bob", "");
        fake.put("dev", AppConfigEntry.Scope.BIZ, "shop", "b", "2",
                AppConfigEntry.ValueType.INT, false, "bob", "");
        GmAppConfigService service = service("ENV/debug.level");

        assertEquals(3, service.list(null, null).size(), "不给过滤条件就是全部");
        assertEquals(1, service.list("ENV", null).size());
        assertEquals(2, service.list("BIZ", null).size());
        assertEquals(1, service.list("BIZ", "item").size());
        assertTrue(service.list("ENV", null).get(0).writable(), "白名单内的键要标出来");
        assertFalse(service.list("BIZ", null).get(0).writable());
    }

    @Test
    void viewShowsHowLongTheValueHasBeenLive() {
        assertTrue(service().list(null, null).isEmpty());

        fake.put("dev", AppConfigEntry.Scope.BIZ, "item", "a", "1",
                AppConfigEntry.ValueType.INT, false, "bob", "");
        GmAppConfigView view = service("BIZ/item.a").list("BIZ", "item").get(0);

        assertTrue(view.ageMs() >= 0, "有「已生效多久」这个可读的量，才知道值是不是很久没人管");
        assertEquals(1L, view.version() > 0 ? 1L : 0L, "行应带批次号");
    }

    @Test
    void versionIsExposedForReconciliation() {
        fake.put("dev", AppConfigEntry.Scope.BIZ, "item", "a", "1",
                AppConfigEntry.ValueType.INT, false, "bob", "");
        assertEquals(1L, service().version(), "版本号是环境级的（单例一行）");
    }

    // ------------------------------------------------------------------ 替身

    /**
     * 内存里的 {@code app_config}：替数据库，不替规则。
     *
     * <p>{@code put} 故意走真实的 {@link AppConfigEntry.ValueType#normalize}，
     * 这样「值不符合类型要拒」这条用例测的是生产同一份规则。
     */
    private static final class FakeConfig implements AppConfigStore, AppConfigWriter {

        private final Map<String, AppConfigEntry> rows = new LinkedHashMap<String, AppConfigEntry>();

        private long version;

        private int putCalls;

        private int deleteCalls;

        @Override
        public List<AppConfigEntry> all() {
            return new ArrayList<AppConfigEntry>(rows.values());
        }

        @Override
        public long version() {
            return version;
        }

        @Override
        public AppConfigEntry put(String env, AppConfigEntry.Scope scope, String group, String key,
                                  String value, AppConfigEntry.ValueType type, boolean restartRequired,
                                  String operator, String reason) {
            putCalls++;
            AppConfigEntry stored = new AppConfigEntry(env, scope, group, key,
                    type.normalize(value), type, restartRequired, operator, reason,
                    NOW + version, ++version);
            rows.put(id(scope, group, key), stored);
            return stored;
        }

        @Override
        public boolean delete(String env, AppConfigEntry.Scope scope, String group, String key,
                              String operator, String reason) {
            deleteCalls++;
            if (rows.remove(id(scope, group, key)) == null) {
                return false;
            }
            version++;
            return true;
        }

        @Override
        public long publish(String env, List<AppConfigEntry> entries, List<Key> deleteKeys,
                            String source, String digest, int rowsParsed, String operator,
                            String reason, long nowMs) {
            for (AppConfigEntry entry : entries) {
                rows.put(id(entry.scope(), entry.group(), entry.key()), entry);
            }
            for (Key key : deleteKeys) {
                rows.remove(id(key.scope(), key.group(), key.key()));
            }
            return ++version;
        }

        boolean exists(AppConfigEntry.Scope scope, String group, String key) {
            return rows.containsKey(id(scope, group, key));
        }

        Optional<AppConfigEntry> find(AppConfigEntry.Scope scope, String group, String key) {
            return Optional.ofNullable(rows.get(id(scope, group, key)));
        }

        private static String id(AppConfigEntry.Scope scope, String group, String key) {
            return scope + "/" + (group == null ? "" : group) + "." + key;
        }
    }
}
