package com.zyd.game.loginserver.zone;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.zyd.game.loginserver.LoginProperties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 灰度分流：稳定分组、版本优先、区服可见性、可回滚（关闭即默认组）。 */
class CanaryRouterTest {

    private static LoginProperties.Canary canary(boolean enabled, Map<String, Integer> groups,
                                                 Map<String, String> versionGroups) {
        return new LoginProperties.Canary(enabled, groups, versionGroups, "canary:", Map.of());
    }

    @Test
    void disabledAlwaysDefault() {
        CanaryRouter router = new CanaryRouter(canary(false, Map.of("canary-a", 100), Map.of()));
        assertEquals(CanaryRouter.DEFAULT_GROUP, router.groupOf(123L, "1.0.0"));
    }

    @Test
    void versionGroupWinsOverPercentage() {
        CanaryRouter router = new CanaryRouter(canary(true, Map.of("canary-a", 0),
                Map.of("2.0.0-beta", "canary-b")));
        assertEquals("canary-b", router.groupOf(123L, "2.0.0-beta"));
        assertEquals(CanaryRouter.DEFAULT_GROUP, router.groupOf(123L, "1.0.0"));
    }

    @Test
    void percentageIsStableForSameAccountAndVersion() {
        LoginProperties.Canary config = canary(true, Map.of("canary-a", 50), Map.of());
        CanaryRouter router = new CanaryRouter(config);
        String first = router.groupOf(42L, "1.0.0");
        for (int i = 0; i < 100; i++) {
            assertEquals(first, router.groupOf(42L, "1.0.0"), "同账号同版本必须稳定");
        }
        // 另一个实例（重启 / 另一个节点）给出同一结果：分组只依赖输入。
        assertEquals(first, new CanaryRouter(config).groupOf(42L, "1.0.0"));
    }

    @Test
    void percentageSplitsPopulationNearConfiguredShare() {
        CanaryRouter router = new CanaryRouter(canary(true, Map.of("canary-a", 10), Map.of()));
        int canary = 0;
        int total = 10_000;
        for (long account = 1; account <= total; account++) {
            if ("canary-a".equals(router.groupOf(account, "1.0.0"))) {
                canary++;
            }
        }
        // 10% 配置下允许 ±1 个百分点：断言的是“真的在分流”，不是精确的哈希分布。
        assertTrue(canary > total * 0.08 && canary < total * 0.12, "实际分流比例偏差过大：" + canary);
    }

    @Test
    void shrinkingPercentageIsRollback() {
        CanaryRouter wide = new CanaryRouter(canary(true, Map.of("canary-a", 100), Map.of()));
        CanaryRouter narrow = new CanaryRouter(canary(true, Map.of("canary-a", 0), Map.of()));
        // 100% → 0% 时所有人回到默认组：改配置即回滚。
        for (long account = 1; account <= 50; account++) {
            assertEquals("canary-a", wide.groupOf(account, "1.0.0"));
            assertEquals(CanaryRouter.DEFAULT_GROUP, narrow.groupOf(account, "1.0.0"));
        }
    }

    @Test
    void zoneVisibilityFollowsCanaryTag() {
        CanaryRouter router = new CanaryRouter(canary(true, Map.of(), Map.of()));
        LoginProperties.Zone open = new LoginProperties.Zone(1, 1, "s1", "h:1", true, "h:1");
        LoginProperties.Zone onlyA = new LoginProperties.Zone(2, 2, "s2", "h:2", true, "h:2", "canary:canary-a");
        LoginProperties.Zone multi = new LoginProperties.Zone(3, 3, "s3", "h:3", true, "h:3",
                "pvp,canary:canary-a;canary:canary-b");

        assertTrue(router.visible(open, "canary-a"), "无标签区服对所有组可见");
        assertTrue(router.visible(onlyA, "canary-a"));
        assertFalse(router.visible(onlyA, CanaryRouter.DEFAULT_GROUP));
        assertTrue(router.visible(multi, "canary-b"));
        assertFalse(router.visible(multi, "canary-c"));
        assertEquals(List.of("canary-a", "canary-b"), router.canaryGroups(multi.tag()));
    }

    @Test
    void snapshotGroupMappingDefaultsToGroupName() {
        CanaryRouter router = new CanaryRouter(new LoginProperties.Canary(true, Map.of(), Map.of(),
                "canary:", Map.of("canary-b", "canary-a")));
        assertEquals("canary-a", router.snapshotGroupOf("canary-b"));
        assertEquals("canary-c", router.snapshotGroupOf("canary-c"));
        assertEquals("default", router.snapshotGroupOf(" "));
    }

    @Test
    void sameAccountSeesDifferentZonesPerGroup() {
        // 同一账号、同一区服目录：默认组看到默认区，灰度组看到灰度区（经 /zones 的可见性过滤）。
        CanaryRouter router = new CanaryRouter(canary(true, Map.of("canary-a", 100), Map.of()));
        LoginProperties.Zone common = new LoginProperties.Zone(1, 1, "s1", "10.0.0.1:7001", true, "10.0.0.1:7001");
        LoginProperties.Zone canaryZone = new LoginProperties.Zone(2, 2, "s2", "10.0.0.2:7002", true, "10.0.0.2:7002",
                "canary:canary-a");
        List<LoginProperties.Zone> all = List.of(common, canaryZone);

        String group = router.groupOf(42L, "1.0.0");
        assertEquals("canary-a", group);
        List<String> canaryHosts = all.stream().filter(z -> router.visible(z, group))
                .map(LoginProperties.Zone::hostPort).toList();
        List<String> defaultHosts = all.stream().filter(z -> router.visible(z, CanaryRouter.DEFAULT_GROUP))
                .map(LoginProperties.Zone::hostPort).toList();

        assertEquals(List.of("10.0.0.1:7001", "10.0.0.2:7002"), canaryHosts);
        assertEquals(List.of("10.0.0.1:7001"), defaultHosts, "灰度区对默认组不可见");
    }

    @Test
    void invalidConfigurationFailsFast() {
        assertThrows(IllegalArgumentException.class,
                () -> new LoginProperties.Canary(true, Map.of("bad group", 10), Map.of(), "canary:", Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new LoginProperties.Canary(true, Map.of("a", 101), Map.of(), "canary:", Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new LoginProperties.Canary(true, Map.of(), Map.of("1.0", "bad/group"), "canary:", Map.of()));
    }

    @Test
    void groupNameRulesAlignWithClientAndGm() {
        // 客户端 groups.ts 与 GM AssetReleaseStore 允许 . 且最长 32：服务端不能再把这类有效组名拒掉。
        String dotted = "canary_a.1";
        String longest = "a".repeat(32);
        LoginProperties.Canary accepted = new LoginProperties.Canary(true,
                Map.of(dotted, 100, longest, 100), Map.of(), "canary:", Map.of());
        assertTrue(accepted.groups().containsKey(dotted));
        assertTrue(accepted.groups().containsKey(longest));
        assertThrows(IllegalArgumentException.class,
                () -> new LoginProperties.Canary(true, Map.of("a".repeat(33), 100), Map.of(), "canary:", Map.of()));
    }
}
