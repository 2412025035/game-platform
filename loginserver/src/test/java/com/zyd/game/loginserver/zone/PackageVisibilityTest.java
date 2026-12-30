package com.zyd.game.loginserver.zone;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.misc.config.CommonConfigCache;
import com.zyd.game.misc.config.ConfigRowSource;
import com.zyd.game.misc.config.PackageStateConfigCache;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 包体可见性规则：id 规范化、标签分隔符、判定优先级、配置缺失 fail-open 与包版本口径。
 */
class PackageVisibilityTest {

    private static final LoginProperties.Zone VIP =
            new LoginProperties.Zone(1, 11, "s1", "10.0.0.1:7001", true, "10.0.0.1:7001", "vip");
    private static final LoginProperties.Zone INTERNAL =
            new LoginProperties.Zone(2, 22, "s2", "10.0.0.2:7002", true, "10.0.0.2:7002", "internal");
    private static final LoginProperties.Zone VIP_GOLD =
            new LoginProperties.Zone(3, 33, "s3", "10.0.0.3:7003", true, "10.0.0.3:7003", "vip#gold");
    private static final LoginProperties.Zone PLAIN =
            new LoginProperties.Zone(4, 44, "s4", "10.0.0.4:7004", true, "10.0.0.4:7004", "");

    private static PackageVisibility visibility(String version, List<List<String>> packageRows) {
        ConfigRowSource source = sql -> {
            if (sql.contains("FROM commonconfig")) {
                return List.of(Arrays.asList("defaultPackageVersion", version));
            }
            if (sql.contains("FROM packagestateconfig")) {
                return packageRows;
            }
            throw new IllegalArgumentException("unexpected sql: " + sql);
        };
        CommonConfigCache common = new CommonConfigCache(source);
        PackageStateConfigCache packageState = new PackageStateConfigCache(source);
        common.reload();
        packageState.reload();
        return new PackageVisibility(1, common, packageState);
    }

    private static List<String> row(String packageId, String allowed, String hidden, String deny) {
        return row("1.0", packageId, allowed, hidden, deny);
    }

    private static List<String> row(String version, String packageId, String allowed, String hidden, String deny) {
        return Arrays.asList("1", packageId, version, allowed, hidden, deny, "", "", "", "1");
    }

    @Test
    void normalizePackageIdAcceptsOnlyCanonicalPositiveDigits() {
        assertEquals("1", PackageVisibility.normalizePackageId(" 1 "));
        assertEquals("1234567890", PackageVisibility.normalizePackageId("1234567890"));
        assertNull(PackageVisibility.normalizePackageId(null));
        assertNull(PackageVisibility.normalizePackageId(""));
        assertNull(PackageVisibility.normalizePackageId("01"));
        assertNull(PackageVisibility.normalizePackageId("0"));
        assertNull(PackageVisibility.normalizePackageId("-1"));
        assertNull(PackageVisibility.normalizePackageId("12345678901"));
        assertNull(PackageVisibility.normalizePackageId("12a"));
    }

    @Test
    void parseZoneTagsSplitsAllSupportedSeparators() {
        assertEquals(Set.of("vip", "gold", "canary:a", "b"),
                PackageVisibility.parseZoneTags("vip#gold, canary:a;b"));
        assertEquals(Set.of(), PackageVisibility.parseZoneTags(null));
        assertEquals(Set.of(), PackageVisibility.parseZoneTags("  "));
    }

    @Test
    void denyAndAllowedMissTakePrecedenceOverHidden() {
        PackageVisibility visibility = visibility("1.0", List.of(row("1", "vip", "gold", "internal")));
        PackageVisibility.Decision d = visibility.evaluate("1");

        assertTrue(d.filtered());
        assertEquals(PackageVisibility.Verdict.ALLOW, d.verdict(VIP));
        assertEquals(PackageVisibility.Verdict.DENY, d.verdict(INTERNAL));
        assertEquals(PackageVisibility.Verdict.DENY, d.verdict(PLAIN), "Allowed 非空且未命中应拒绝");
        assertEquals(PackageVisibility.Verdict.HIDDEN, d.verdict(VIP_GOLD), "命中 Allowed 后命中 Hidden");
    }

    @Test
    void hiddenOnlyHidesWithoutDenying() {
        PackageVisibility visibility = visibility("1.0", List.of(row("2", "", "gold", "internal")));
        PackageVisibility.Decision d = visibility.evaluate("2");

        assertEquals(PackageVisibility.Verdict.HIDDEN, d.verdict(VIP_GOLD));
        assertFalse(d.displayable(VIP_GOLD));
        assertEquals(PackageVisibility.Verdict.ALLOW, d.verdict(PLAIN));
        assertEquals(PackageVisibility.Verdict.DENY, d.verdict(INTERNAL));
    }

    @Test
    void missingPackageStateIsUnfilteredFailOpen() {
        PackageVisibility visibility = visibility("1.0", List.of());
        PackageVisibility.Decision d = visibility.evaluate("99");

        assertFalse(d.filtered());
        assertEquals("package_state_not_found", d.bypassReason());
        assertEquals(PackageVisibility.Verdict.ALLOW, d.verdict(INTERNAL));
        assertTrue(d.displayable(VIP_GOLD));
    }

    @Test
    void versionComesFromCommonConfigDefaultPackageVersion() {
        PackageVisibility visibility = visibility("2.0", List.of(row("2.0", "1", "", "", "internal")));
        PackageVisibility.Decision d = visibility.evaluate("1");

        assertEquals("2.0", d.version());
        assertTrue(d.filtered(), "必须用环境资源库的 defaultPackageVersion 命中对应版本行");
        assertEquals(PackageVisibility.Verdict.DENY, d.verdict(INTERNAL));
    }

    @Test
    void disabledVisibilityNeverFilters() {
        PackageVisibility.Decision d = PackageVisibility.disabled(1).evaluate("1");
        assertFalse(d.filtered());
        assertTrue(d.displayable(INTERNAL));
    }
}
