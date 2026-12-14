package com.zyd.game.gameserver.config.tables;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * <b>配置来源的优先级</b>：显式 source &gt; configDir 隐含 file &gt; 默认 db。
 *
 * <p>这几条是部署行为的分界线：写错一条，升级后要么起不来（默认 db 但没配库），
 * 要么悄悄读错来源（明明配了 dir 却去读库）。用例全部围绕「不连库」的判定，
 * 真正连库的路径由集成环境验证。
 */
public class ConfigSnapshotSourcesTest {

    private final Map<String, String> saved = new HashMap<>();

    private static final String[] KEYS = {
            ConfigTablesInitial.CONFIG_SOURCE_PROPERTY,
            ConfigTablesInitial.CONFIG_DIR_PROPERTY,
            ConfigTablesInitial.LEGACY_CONFIG_DIR_PROPERTY,
            ConfigTablesInitial.CONFIG_ENV_PROPERTY,
            "com.zyd.game.configSnapshotJdbcUrl",
            "com.zyd.game.configSnapshotJdbcUser",
            "com.zyd.game.configSnapshotCacheDir",
    };

    @Before
    public void saveAndClear() {
        for (String key : KEYS) {
            saved.put(key, System.getProperty(key));
            System.clearProperty(key);
        }
    }

    @After
    public void restore() {
        for (String key : KEYS) {
            String value = saved.get(key);
            if (value == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, value);
            }
        }
    }

    @Test
    public void defaultsToDbWhenNothingConfigured() {
        ConfigSnapshotSource source = ConfigSnapshotSources.forProcess();
        assertNotNull("两者都没配时默认走库", source);
        try {
            source.materialize();
            fail("没有配库连接时必须在 materialize 阶段失败");
        } catch (IllegalStateException e) {
            assertTrue("消息要指名缺的键：" + e.getMessage(),
                    e.getMessage().contains("configSnapshotJdbcUrl"));
        }
    }

    @Test
    public void configDirImpliesFileMode() {
        System.setProperty(ConfigTablesInitial.CONFIG_DIR_PROPERTY, "D:/config/content");
        assertNull("配了 configDir 就按文件模式", ConfigSnapshotSources.forProcess());
    }

    @Test
    public void explicitFileModeWins() {
        System.setProperty(ConfigTablesInitial.CONFIG_SOURCE_PROPERTY, "file");
        System.setProperty(ConfigTablesInitial.CONFIG_DIR_PROPERTY, "D:/config/content");
        assertNull(ConfigSnapshotSources.forProcess());
    }

    @Test
    public void explicitDbWinsOverConfigDir() {
        System.setProperty(ConfigTablesInitial.CONFIG_SOURCE_PROPERTY, "db");
        System.setProperty(ConfigTablesInitial.CONFIG_DIR_PROPERTY, "D:/config/content");
        assertNotNull("显式 db 必须压过 configDir", ConfigSnapshotSources.forProcess());
    }

    @Test
    public void dbWithoutEnvFailsNamingEnv() {
        System.setProperty("com.zyd.game.configSnapshotJdbcUrl", "jdbc:mysql://127.0.0.1:3306/platform_config");
        ConfigSnapshotSource source = ConfigSnapshotSources.forProcess();
        try {
            source.materialize();
            fail("没配环境时必须在 materialize 阶段失败");
        } catch (IllegalStateException e) {
            assertTrue("消息要指名环境键：" + e.getMessage(),
                    e.getMessage().contains(ConfigTablesInitial.CONFIG_ENV_PROPERTY));
        }
    }

    @Test
    public void unknownSourceFailsLoudly() {
        System.setProperty(ConfigTablesInitial.CONFIG_SOURCE_PROPERTY, "数据库");
        ConfigSnapshotSource source = ConfigSnapshotSources.forProcess();
        try {
            source.materialize();
            fail("不认识的来源不能静默当成 db 或 file");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("只支持 db / file"));
        }
    }

    /**
     * 快照库连接从资源库连接推导：<b>同实例、只换库名</b>，参数段原样保留。
     *
     * <p>零参数启动靠的就是这条推导（本地开发不写任何 {@code -D}），推错库名的表现是
     * 「config_snapshot 不存在」，会被误读成「表没建」。
     */
    @Test
    public void snapshotUrlKeepsTheInstanceAndSwapsTheDatabase() {
        assertEquals("jdbc:mysql://127.0.0.1:3306/platform_config?permitMysqlScheme=true",
                ConfigSnapshotSources.platformConfigUrl(
                        "jdbc:mysql://127.0.0.1:3306/resource?permitMysqlScheme=true"));
        assertEquals("jdbc:mysql://db.example.com:3307/platform_config",
                ConfigSnapshotSources.platformConfigUrl(
                        "jdbc:mysql://db.example.com:3307/resource"));
        assertEquals("jdbc:mysql://host:3306/platform_config?useSSL=false",
                ConfigSnapshotSources.platformConfigUrl(
                        "jdbc:mysql://host:3306/?useSSL=false"));
    }

    /**
     * 默认缓存目录固定在用户目录下，与工作目录无关：否则从仓库根和 mainserver 目录
     * 启动会各留一份 {@code config-cache}。
     */
    @Test
    public void defaultCacheDirIsUnderUserHomeNotWorkingDirectory() {
        String expected = java.nio.file.Path.of(System.getProperty("user.home"),
                ".game-platform", "config-cache").toAbsolutePath().normalize().toString();
        assertEquals(expected,
                ConfigSnapshotSources.defaultCacheDir().toAbsolutePath().normalize().toString());
    }

    @Test
    public void snapshotUrlIsNotGuessedFromUnknownUrlForms() {
        assertNull("没有 // 段的形态不猜（猜错会让查询打到别的库）",
                ConfigSnapshotSources.platformConfigUrl("jdbc:h2:mem:test"));
        assertNull(ConfigSnapshotSources.platformConfigUrl("   "));
        assertNull(ConfigSnapshotSources.platformConfigUrl(null));
    }

    /**
     * 扩容落库连的是 {@code platform_gm}：同实例、只换库名。
     *
     * <p>推错库名的表现是「GM 查不到扩容记录」，而表其实是有的（在另一个库）。
     */
    @Test
    public void expansionLogUrlPointsAtPlatformGmOnTheSameInstance() {
        assertEquals("jdbc:mysql://127.0.0.1:3306/platform_gm?permitMysqlScheme=true",
                ConfigSnapshotSources.platformGmUrl(
                        "jdbc:mysql://127.0.0.1:3306/resource?permitMysqlScheme=true"));
        assertEquals("jdbc:mysql://db.example.com:3307/platform_gm",
                ConfigSnapshotSources.platformGmUrl("jdbc:mysql://db.example.com:3307/resource"));
        assertNull("不认识的形态不猜", ConfigSnapshotSources.platformGmUrl("jdbc:h2:mem:test"));
        assertNull(ConfigSnapshotSources.platformGmUrl(null));
    }
}