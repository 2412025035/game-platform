package com.zyd.game.misc.configparam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/**
 * {@link ConfigParamMerger} 的用例：四条合并规则 + 一条「点号不撞键」的守卫。
 *
 * <p>这些都是纯逻辑，不需要数据库 —— 真库用例只补「列名与 SQL 对不对」那一段。
 */
public class ConfigParamMergerTest {

    /** 2026-11-27 16:00 +08:00 */
    private static final long NOW = 1795766400000L;

    private static ConfigParamBase base(String table, String key, String value) {
        return new ConfigParamBase(table, key, value);
    }

    private static ConfigParamOverride override(String table, String key, String value, long expireAtMs) {
        return new ConfigParamOverride(table, key, value, "ops", "工单 A-1", expireAtMs);
    }

    private static List<ConfigParamValue> merge(List<ConfigParamBase> base, List<ConfigParamOverride> overrides) {
        return ConfigParamMerger.merge(base, overrides, NOW);
    }

    private static ConfigParamValue find(List<ConfigParamValue> values, String table, String key) {
        for (ConfigParamValue value : values) {
            if (value.table().equals(table) && value.key().equals(key)) {
                return value;
            }
        }
        throw new AssertionError("结果里没有 " + table + "." + key + "：" + values);
    }

    @Test
    public void overrideWinsOverBase() {
        List<ConfigParamValue> values = merge(
                List.of(base("activity", "openCost", "200")),
                List.of(override("activity", "openCost", "180", NOW + 1000L)));

        ConfigParamValue value = find(values, "activity", "openCost");
        assertEquals("生效值取覆盖", "180", value.effectiveValue());
        assertEquals("base 仍要能读到（GM 页面要显示 base → 覆盖）", "200", value.baseValue());
        assertTrue(value.isOverridden());
        assertEquals("ops", value.override().operator());
    }

    @Test
    public void expiredOverrideIsIgnored() {
        List<ConfigParamValue> values = merge(
                List.of(base("activity", "openCost", "200")),
                List.of(override("activity", "openCost", "180", NOW)));

        ConfigParamValue value = find(values, "activity", "openCost");
        assertEquals("到期那一刻即失效（expireAtMs > nowMs 才算生效）", "200", value.effectiveValue());
        assertFalse(value.isOverridden());
        assertNull("过期覆盖不该留在结果里", value.override());
    }

    @Test
    public void overrideWithoutBaseIsKept() {
        List<ConfigParamValue> values = merge(
                List.of(),
                List.of(override("activity", "newKey", "1", NOW + 1000L)));

        ConfigParamValue value = find(values, "activity", "newKey");
        assertEquals("GM 给「导出还不知道」的键设覆盖必须立刻生效", "1", value.effectiveValue());
        assertNull("base 是 null，表示导出里没有这个键（与「base 是空串」不同）", value.baseValue());
        assertTrue(value.isOverridden());
    }

    @Test
    public void duplicateActiveOverridesThrow() {
        try {
            merge(List.of(base("activity", "openCost", "200")),
                    List.of(override("activity", "openCost", "180", NOW + 1000L),
                            override("activity", "openCost", "170", NOW + 2000L)));
            fail("同一键两条生效覆盖必须抛：随便挑一条会让读取结果看起来正常，实际取决于行顺序");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("同一键有两条生效覆盖"));
        }
    }

    @Test
    public void duplicateBaseThrows() {
        try {
            merge(List.of(base("activity", "openCost", "200"), base("activity", "openCost", "100")),
                    List.of());
            fail("base 同一键出现两次说明读到的不是一张表，此时「哪一行生效」没有答案");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("base 里同一键出现了两次"));
        }
    }

    @Test
    public void resultIsSortedByTableThenKey() {
        List<ConfigParamValue> values = merge(
                List.of(base("shop", "refreshHour", "4"),
                        base("activity", "openCost", "200"),
                        base("activity", "dropRate", "0.05")),
                List.of());

        List<String> ids = new ArrayList<String>();
        for (ConfigParamValue value : values) {
            ids.add(value.id());
        }
        assertEquals(List.of("activity.dropRate", "activity.openCost", "shop.refreshHour"), ids);
    }

    @Test
    public void dottedNamesDoNotCollide() {
        // 表名与键名都允许点号："a.b" + "c" 与 "a" + "b.c" 拼出来的字符串相同，
        // 所以合并必须按 (表, 键) 两个字段比较，不能按拼接后的字符串当 Map 键。
        List<ConfigParamValue> values = merge(
                List.of(base("a.b", "c", "1"), base("a", "b.c", "2")),
                List.of());

        assertEquals("两条参数都要在（拼字符串当键会让其中一条覆盖另一条）", 2, values.size());
        assertEquals("1", find(values, "a.b", "c").effectiveValue());
        assertEquals("2", find(values, "a", "b.c").effectiveValue());
    }
}
