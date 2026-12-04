package com.zyd.game.misc.configparam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.PlatformConfigFixture;

/**
 * <b>真实数据库上的运营参数读取</b>：验证 {@link JdbcConfigParamStore} 的 SQL 与
 * {@code db/schema/11-platform_config.schema.sql} 里的两张表真的对得上。
 *
 * <h2>它补的是纯逻辑用例补不到的那一段</h2>
 * {@code ConfigParamMergerTest} 只证明「合并规则对不对」。列名写错、{@code IsActive} 漏判、
 * {@code ExpireAtMs} 的比较方向写反，这些都不会编译失败，只会让线上读到「不生效的覆盖」或
 * 「已经撤销的覆盖」—— 而现象是「GM 说改了，游戏里没变」或「撤销了还在生效」，两者都很难查。
 *
 * <h2>夹具</h2>
 * 建库与建表脚本由 {@link PlatformConfigFixture} 负责（与玩法配置那组用例共用），
 * 测试库是 {@code platform_test_configparam}，<b>不会碰生产库</b>。
 * 缺 {@code -Dplatform.db.properties} 时整类跳过（见夹具注释）。
 */
public class JdbcConfigParamStoreTest {

    /** 测试库名：与生产库 {@code platform_config} 分开，用例只在自己建的库里增删行。 */
    private static final String FIXTURE_DATABASE = "platform_test_configparam";

    private static final String ENV = "dev";

    /** 2026-11-27 16:00 +08:00（固定时钟：到期判定必须可复现） */
    private static final long NOW = 1795766400000L;

    private static Jdbc jdbc;

    @BeforeClass
    public static void openDatabase() {
        jdbc = PlatformConfigFixture.open(FIXTURE_DATABASE);
    }

    @Before
    public void cleanTables() {
        jdbc.update("DELETE FROM config_param");
        jdbc.update("DELETE FROM config_override");
    }

    private static ConfigParamStore store() {
        return new JdbcConfigParamStore(jdbc, ENV, () -> NOW);
    }

    private static void insertBase(String env, String table, String key, String value) {
        jdbc.update("INSERT INTO config_param (Env, TableName, ParamKey, ParamValue, Version, UpdatedAtMs)"
                + " VALUES (?, ?, ?, ?, 1, ?)", env, table, key, value, NOW);
    }

    private static void insertOverride(
            String env, String table, String key, String value, int isActive, long expireAtMs) {
        jdbc.update("INSERT INTO config_override"
                        + " (Env, TableName, ParamKey, ParamValue, Operator, Reason, CreatedAtMs, ExpireAtMs, IsActive)"
                        + " VALUES (?, ?, ?, ?, 'ops', '工单 A-1', ?, ?, ?)",
                env, table, key, value, NOW, expireAtMs, isActive);
    }

    @Test
    public void baseOnlyIsRead() {
        insertBase(ENV, "activity", "openCost", "200");

        List<ConfigParamValue> values = store().all();

        assertEquals(1, values.size());
        ConfigParamValue value = values.get(0);
        assertEquals("activity", value.table());
        assertEquals("openCost", value.key());
        assertEquals("200", value.effectiveValue());
        assertFalse(value.isOverridden());
    }

    @Test
    public void activeOverrideWinsAndKeepsProvenance() {
        insertBase(ENV, "activity", "openCost", "200");
        insertOverride(ENV, "activity", "openCost", "180", 1, NOW + 86_400_000L);

        ConfigParamValue value = store().value("activity", "openCost").orElseThrow();

        assertEquals("生效值取覆盖", "180", value.effectiveValue());
        assertEquals("base 仍要能读到（GM 页面显示 base → 覆盖）", "200", value.baseValue());
        assertTrue(value.isOverridden());
        assertEquals("ops", value.override().operator());
        assertEquals("工单 A-1", value.override().reason());
        assertEquals(NOW + 86_400_000L, value.override().expireAtMs());
    }

    @Test
    public void expiredOverrideIsIgnored() {
        insertBase(ENV, "activity", "openCost", "200");
        insertOverride(ENV, "activity", "openCost", "180", 1, NOW);

        ConfigParamValue value = store().value("activity", "openCost").orElseThrow();

        assertEquals("到期那一刻即失效", "200", value.effectiveValue());
        assertFalse(value.isOverridden());
    }

    @Test
    public void revokedOverrideIsIgnored() {
        insertBase(ENV, "activity", "openCost", "200");
        // 到期时刻还在未来，但已被人撤销（IsActive=0）—— 两个条件缺一不可
        insertOverride(ENV, "activity", "openCost", "180", 0, NOW + 86_400_000L);

        ConfigParamValue value = store().value("activity", "openCost").orElseThrow();

        assertEquals("撤销的覆盖不能再生效（只看 ExpireAtMs 会读成 180）", "200", value.effectiveValue());
        assertFalse(value.isOverridden());
    }

    @Test
    public void otherEnvIsInvisible() {
        insertBase(ENV, "activity", "openCost", "200");
        insertBase("prod", "activity", "openCost", "999");
        insertOverride("prod", "activity", "openCost", "888", 1, NOW + 86_400_000L);

        ConfigParamValue value = store().value("activity", "openCost").orElseThrow();

        assertEquals("环境隔离：别的环境的 base 与覆盖都不能进来", "200", value.effectiveValue());
        assertEquals(1, store().all().size());
    }

    @Test
    public void overrideWithoutBaseIsReadable() {
        insertOverride(ENV, "activity", "newKey", "1", 1, NOW + 86_400_000L);

        ConfigParamValue value = store().value("activity", "newKey").orElseThrow();

        assertEquals("GM 给「导出还不知道」的键设的覆盖必须立刻生效", "1", value.effectiveValue());
        assertNull("base 是 null，表示导出里没有这个键（与「base 是空串」不同）", value.baseValue());
    }

    @Test
    public void tableViewReturnsEffectiveValues() {
        insertBase(ENV, "activity", "openCost", "200");
        insertBase(ENV, "activity", "dropRate", "0.05");
        insertBase(ENV, "shop", "refreshHour", "4");
        insertOverride(ENV, "activity", "openCost", "180", 1, NOW + 86_400_000L);

        Map<String, String> activity = store().table("activity");

        assertEquals("只返回这张表的键", 2, activity.size());
        assertEquals("180", activity.get("openCost"));
        assertEquals("0.05", activity.get("dropRate"));
        assertEquals("顺序与 all() 一致（dropRate 在 openCost 前）",
                List.of("dropRate", "openCost"), List.copyOf(activity.keySet()));
    }

    @Test
    public void duplicateActiveOverridesThrow() {
        insertBase(ENV, "activity", "openCost", "200");
        insertOverride(ENV, "activity", "openCost", "180", 1, NOW + 86_400_000L);
        insertOverride(ENV, "activity", "openCost", "170", 1, NOW + 86_400_000L);

        try {
            store().all();
            fail("同一键两条生效覆盖必须抛：MySQL 5.7 没有部分索引，这条只能靠代码守");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("同一键有两条生效覆盖"));
        }
    }

    @Test
    public void missingKeyReturnsEmpty() {
        Optional<ConfigParamValue> value = store().value("activity", "nope");
        assertTrue("查不到就是空，不是异常（也不能折成空串）", value.isEmpty());
    }
}
