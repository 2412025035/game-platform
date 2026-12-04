package com.zyd.game.gameserver.ops.ddl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;

import org.junit.Test;

/**
 * {@link DdlScope} 的库名匹配与取值解析。
 *
 * <h2>为什么「完整匹配」要单独钉</h2>
 * 若写成前缀匹配，{@code user_z7_backup}（人工备份库）也会被当成玩家库执行 DDL ——
 * 备份库可能故意保留旧结构，改它等于毁掉回滚点。这类错误不会报错，只会在某天发现备份没用。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link DdlScope#matches(String)} 改成恒 {@code true} → {@link #nonShardDatabasesAreExcluded()} 红。
 */
public class DdlScopeTest {

    @Test
    public void userScopeMatchesOnlyShardedPlayerDatabases() {
        assertTrue(DdlScope.USER.matches("user_z7"));
        assertTrue(DdlScope.USER.matches("user_z180"));
        assertFalse("单元库不是玩家库", DdlScope.USER.matches("zone_u70"));
        assertFalse("单库模式的 user 不是分片库", DdlScope.USER.matches("user"));
        assertFalse("前缀相同但不是分片命名", DdlScope.USER.matches("user_z7_backup"));
        assertFalse(DdlScope.USER.matches(null));
    }

    @Test
    public void zoneScopeMatchesOnlyShardedUnitDatabases() {
        assertTrue(DdlScope.ZONE.matches("zone_u70"));
        assertFalse(DdlScope.ZONE.matches("user_z7"));
        assertFalse(DdlScope.ZONE.matches("zone"));
        assertFalse(DdlScope.ZONE.matches("zone_u70_old"));
    }

    @Test
    public void allScopeMatchesBoth() {
        assertTrue(DdlScope.ALL.matches("user_z7"));
        assertTrue(DdlScope.ALL.matches("zone_u70"));
    }

    @Test
    public void nonShardDatabasesAreExcluded() {
        for (String database : new String[]{"user", "zone", "userlog", "account", "platform_gm", "mysql"}) {
            assertFalse("不应匹配：" + database, DdlScope.ALL.matches(database));
        }
    }

    @Test
    public void parseAcceptsTheThreeCliValuesAndRejectsOthers() {
        assertEquals(DdlScope.USER, DdlScope.parse("user"));
        assertEquals(DdlScope.ZONE, DdlScope.parse(" ZONE "));
        assertEquals(DdlScope.ALL, DdlScope.parse("all"));
        assertEquals(DdlScope.RESOURCE, DdlScope.parse("resource"));
        assertEquals(DdlScope.CONFIG, DdlScope.parse("CONFIG"));
        assertEquals(DdlScope.GM, DdlScope.parse("gm"));
        assertEquals(DdlScope.WARZONE, DdlScope.parse("warzone"));

        try {
            DdlScope.parse("players");
            fail("不认识的 --scope 必须报错（静默当成 all 会把单元库也改了）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("players"));
            assertTrue(expected.getMessage().contains("all"));
        }
        try {
            DdlScope.parse("");
            fail("空 scope 必须报错");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("--scope"));
        }
    }

    @Test
    public void singleDatabaseScopesNameExactlyOneDatabase() {
        assertEquals(List.of("resource"), DdlScope.RESOURCE.databases());
        assertEquals(List.of("platform_config"), DdlScope.CONFIG.databases());
        assertEquals(List.of("platform_gm"), DdlScope.GM.databases());
        assertEquals(List.of("platform_warzone"), DdlScope.WARZONE.databases());

        assertTrue("分片范围要扫实例", DdlScope.USER.isSharded());
        assertTrue(DdlScope.ALL.isSharded());
        assertFalse("单库范围不扫实例", DdlScope.CONFIG.isSharded());
    }

    @Test
    public void singleDatabaseScopeMatchesOnlyItsOwnDatabase() {
        assertTrue(DdlScope.CONFIG.matches("platform_config"));
        assertFalse("物品表已随玩家分片走，不再有独立的 item 单库", DdlScope.CONFIG.matches("platform_item"));
        assertFalse(DdlScope.CONFIG.matches("platform_config_backup"));
        assertFalse(DdlScope.CONFIG.matches(null));
        assertTrue(DdlScope.RESOURCE.matches("resource"));
        assertFalse("分片库不属于单库范围", DdlScope.RESOURCE.matches("user_z7"));
    }
}
