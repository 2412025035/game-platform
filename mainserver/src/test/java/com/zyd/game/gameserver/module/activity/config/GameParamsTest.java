package com.zyd.game.gameserver.module.activity.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;

import org.junit.Test;

import com.zyd.game.misc.configparam.ConfigParamBase;
import com.zyd.game.misc.configparam.ConfigParamOverride;
import com.zyd.game.misc.configparam.ConfigParamValue;

/**
 * {@link GameParams} 的取值语义：<b>缺省用默认值 / 类型不对就抛 / 点号不撞键</b>。
 *
 * <h2>为什么这三条必须有用例</h2>
 * <ul>
 *   <li>缺省不用默认值（而是当成空串或 0）→ 升级一次就会改变行为，而没人改过配置；</li>
 *   <li>类型不对静默退回默认值 → 「配了但没生效」变成猜谜，运营会反复改值；</li>
 *   <li>点号撞键 → 某个参数莫名取了别人的值，而且看起来完全正常。</li>
 * </ul>
 */
public class GameParamsTest {

    private static ConfigParamValue value(String table, String key, String baseValue) {
        return new ConfigParamValue(table, key, baseValue, null);
    }

    private static ConfigParamValue overridden(String table, String key, String base, String override) {
        // 最后一个参数是覆盖的写入时刻（2026-12-10 起覆盖不再有到期时刻）
        return new ConfigParamValue(table, key, base,
                new ConfigParamOverride(table, key, override, "ops", "工单", 1_795_766_400_000L));
    }

    @Test
    public void missingKeyFallsBackToTheCallersDefault() {
        GameParams params = GameParams.of(List.of(value("activity", "openCost", "200")), 1L);

        assertEquals("没配的键必须走调用方的默认值（升级不该改变行为）",
                100, params.intValue("activity", "nope", 100));
        assertEquals("默认值同样适用于长整数", 7L, params.longValue("activity", "nope", 7L));
        assertFalse("默认值同样适用于布尔", params.boolValue("activity", "nope", false));
        assertEquals("原样", "x", params.textOrDefault("activity", "nope", "x"));
        assertTrue(params.text("activity", "nope").isEmpty());
    }

    @Test
    public void typedGettersParseTheStoredStrings() {
        GameParams params = GameParams.of(List.of(
                value("activity", "openCost", "200"),
                value("activity", "maxSeconds", "86400"),
                value("activity", "enabled", "true")), 1L);

        assertEquals(200, params.intValue("activity", "openCost", -1));
        assertEquals(86_400L, params.longValue("activity", "maxSeconds", -1L));
        assertTrue(params.boolValue("activity", "enabled", false));
        assertEquals("200", params.text("activity", "openCost").orElseThrow());
    }

    @Test
    public void boolAcceptsOneAndZero() {
        GameParams params = GameParams.of(List.of(
                value("a", "on", "1"),
                value("a", "off", "0"),
                value("a", "upper", "TRUE")), 1L);

        assertTrue(params.boolValue("a", "on", false));
        assertFalse(params.boolValue("a", "off", true));
        assertTrue(params.boolValue("a", "upper", false));
    }

    @Test
    public void badNumberIsLoud() {
        GameParams params = GameParams.of(List.of(value("activity", "openCost", "两百")), 1L);

        try {
            params.intValue("activity", "openCost", 100);
            fail("配了不是整数的值必须抛，不能静默退回默认值");
        } catch (IllegalStateException expected) {
            assertTrue("消息要带表.键与实际值，否则运维不知道该去改哪一行：" + expected.getMessage(),
                    expected.getMessage().contains("activity.openCost")
                            && expected.getMessage().contains("两百"));
        }
    }

    @Test
    public void badBoolIsLoud() {
        GameParams params = GameParams.of(List.of(value("activity", "enabled", "是")), 1L);

        try {
            params.boolValue("activity", "enabled", false);
            fail("「是」不能被静默当成 false");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("activity.enabled"));
        }
    }

    @Test
    public void overrideValueWinsBecauseSnapshotIsMerged() {
        GameParams params = GameParams.of(List.of(overridden("activity", "openCost", "200", "180")), 1L);

        assertEquals("快照里是合并后的生效值（覆盖优先）", 180, params.intValue("activity", "openCost", -1));
    }

    @Test
    public void dottedNamesDoNotCollide() {
        GameParams params = GameParams.of(List.of(
                value("a.b", "c", "1"),
                value("a", "b.c", "2")), 1L);

        assertEquals(2, params.size());
        assertEquals("1", params.text("a.b", "c").orElseThrow());
        assertEquals("2", params.text("a", "b.c").orElseThrow());
        assertEquals("显示用的键用点号拼接（两条都在）", 2, params.keys().size());
    }

    @Test
    public void emptySnapshotHasNothing() {
        GameParams params = GameParams.empty();

        assertEquals(0, params.size());
        assertEquals(0L, params.loadedAtMs());
        assertEquals(5, params.intValue("a", "b", 5));
    }
}
