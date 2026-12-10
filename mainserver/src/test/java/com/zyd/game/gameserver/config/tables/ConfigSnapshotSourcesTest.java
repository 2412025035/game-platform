package com.zyd.game.gameserver.config.tables;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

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
}
