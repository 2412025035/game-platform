package com.zyd.game.gameserver.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.Test;

import com.zyd.game.misc.config.PackageStateConfig;
import com.zyd.game.misc.config.TagsConfig;
import com.zyd.game.misc.gameplayconfig.GameplayConfigVersion;

/**
 * {@link ConfigFingerprint} 的契约：<b>内容相同 → 指纹相同</b>（与插入顺序、进程无关），
 * <b>任何一处内容不同 → 指纹不同</b>。
 *
 * <h2>为什么这条必须先有用例</h2>
 * 指纹的失效方式是<b>静默</b>的，两个方向都很难从日志看出来：
 * <ul>
 *   <li>「内容一样但指纹不同」→ 每次广播都对端重读、重踢（看起来「比对没生效」，
 *       而运维会以为这是正常行为）；</li>
 *   <li>「内容不同但指纹相同」→ 对端<b>永远不刷</b>，集群长期不一致，而每次应答都是
 *       {@code unchanged}（比报错危险得多）。</li>
 * </ul>
 * 两个方向的判据都只能靠这里：一个是「打乱顺序仍相等」，一个是「改一个字段就不等」。
 *
 * <h2>为什么不用 {@code toString()} 拼快照</h2>
 * {@code Map} 的迭代顺序与 {@code TagsConfig} 里 {@code Set} 的顺序不保证跨进程一致，
 * 直接拼会落进第一个失效方向。用例 {@link #shouldIgnoreInsertionOrder()} 守的就是这条。
 */
public class ConfigFingerprintTest {

    @Test
    public void shouldIgnoreInsertionOrder() {
        Map<String, String> first = new LinkedHashMap<String, String>();
        first.put("a", "1");
        first.put("b", "2");
        first.put("c", "3");
        Map<String, String> second = new LinkedHashMap<String, String>();
        second.put("c", "3");
        second.put("a", "1");
        second.put("b", "2");

        assertEquals("迭代顺序不能影响指纹（否则每次广播都重读）",
                ConfigFingerprint.of(first, Map.of(), null), ConfigFingerprint.of(second, Map.of(), null));
    }

    @Test
    public void shouldChangeWhenACommonValueChanges() {
        assertNotEquals(ConfigFingerprint.of(Map.of("a", "1"), Map.of(), null),
                ConfigFingerprint.of(Map.of("a", "2"), Map.of(), null));
    }

    @Test
    public void shouldChangeWhenAPackageStateFieldChanges() {
        PackageStateConfig base = row("1.0.0", true, "z1", "");
        Map<String, PackageStateConfig> before = Map.of(base.key(), base);

        assertNotEquals("版本变了必须不同", ConfigFingerprint.of(Map.of(), before, null),
                ConfigFingerprint.of(Map.of(), Map.of(base.key(), row("1.0.1", true, "z1", "")), null));
        assertNotEquals("using 变了必须不同", ConfigFingerprint.of(Map.of(), before, null),
                ConfigFingerprint.of(Map.of(), Map.of(base.key(), row("1.0.0", false, "z1", "")), null));
        assertNotEquals("标签变了必须不同", ConfigFingerprint.of(Map.of(), before, null),
                ConfigFingerprint.of(Map.of(), Map.of(base.key(), row("1.0.0", true, "z2", "")), null));
    }

    @Test
    public void shouldIgnoreTheOrderOfTagSets() {
        PackageStateConfig first = new PackageStateConfig(1, "pkg", "1.0.0",
                TagsConfig.parse("b#a", "", ""), TagsConfig.parse("", "", "y#x"), true);
        PackageStateConfig second = new PackageStateConfig(1, "pkg", "1.0.0",
                TagsConfig.parse("a#b", "", ""), TagsConfig.parse("", "", "x#y"), true);

        assertEquals("Set 的迭代顺序同样不能影响指纹",
                ConfigFingerprint.of(Map.of(), Map.of(first.key(), first), null),
                ConfigFingerprint.of(Map.of(), Map.of(second.key(), second), null));
    }

    @Test
    public void shouldChangeWhenAGameplayVersionChanges() {
        assertNotEquals(ConfigFingerprint.of(Map.of(), Map.of(), Map.of("probe_reward", version("probe_reward", 1))),
                ConfigFingerprint.of(Map.of(), Map.of(), Map.of("probe_reward", version("probe_reward", 2))));
    }

    @Test
    public void shouldDistinguishDisabledGameplayFromAnEmptyOne() {
        String disabled = ConfigFingerprint.of(Map.of(), Map.of(), null);
        String empty = ConfigFingerprint.of(Map.of(), Map.of(), Map.of());

        assertTrue("未启用要写成 disabled，与 reloadStatus 同口径", disabled.contains("gameplay=disabled"));
        assertFalse("「没配库」与「配了但一族都没有」不是同一个版本", disabled.equals(empty));
    }

    @Test
    public void shouldBeStableForTheSameContentAcrossInstances() {
        String first = ConfigFingerprint.of(Map.of("k", "v"), Map.of(), Map.of());
        String second = ConfigFingerprint.of(Map.of("k", "v"), Map.of(), Map.of());

        assertEquals("同一份内容算两次必须一样（纯函数）", first, second);
        assertTrue("每段都应是 16 位十六进制，实际：" + first,
                first.matches("common=[0-9a-f]{16} packageState=[0-9a-f]{16} gameplay=[0-9a-f]{16}"));
    }

    private static PackageStateConfig row(String version, boolean using, String zoneTags, String denyTags) {
        return new PackageStateConfig(1, "pkg", version, TagsConfig.parse(zoneTags, "", ""),
                TagsConfig.parse("", "", denyTags), using);
    }

    private static GameplayConfigVersion version(String family, long version) {
        return new GameplayConfigVersion(family, version, "digest", 2, "probe", "", 0L);
    }
}
