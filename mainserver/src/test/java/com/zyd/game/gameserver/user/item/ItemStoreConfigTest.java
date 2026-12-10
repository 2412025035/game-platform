package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.storage.PlatformWriteModes;
import com.zyd.game.misc.storage.snapshot.SnapshotStore;

/**
 * {@link ItemStoreConfig} 的真实库用例：{@link ItemStoreConfig#jdbc()} 与
 * {@link ItemStoreConfig#snapshotSource()} 必须<b>共用同一个池</b>。
 *
 * <p>为什么这条要紧：快照加载与写回、命令记录、流水都要用同一个 {@code Jdbc}。
 * 两套池会让「余额写成功、流水写失败」的窗口变大，连接数也会翻倍 ——
 * 而这两种问题都不会在编译期或假存储上暴露。
 */
public class ItemStoreConfigTest {

    private static final String FIXTURE_DATABASE = "platform_test_item";

    private Path configFile;

    @Before
    public void setUp() {
        // 先确保测试库与表存在（open 内部会做跳过判断）。
        ItemStoreTestDatabase.open(FIXTURE_DATABASE);
        PlatformWriteModes.ensureRegistered();
    }

    @After
    public void cleanup() throws IOException {
        System.clearProperty(ItemStoreConfig.CONFIG_PATH_PROPERTY);
        if (configFile != null) {
            Files.deleteIfExists(configFile);
        }
    }

    @Test
    public void jdbc与snapshotSource共用一个连接池() throws IOException {
        Properties base = ItemStoreTestDatabase.properties();
        String url = ItemStoreTestDatabase.fixtureUrl(base, FIXTURE_DATABASE);
        configFile = Files.createTempFile("item-store-config", ".properties");
        StringBuilder text = new StringBuilder()
                .append("url=").append(url).append('\n')
                .append("user=").append(base.getProperty("user", "")).append('\n')
                .append("password=").append(base.getProperty("password", "")).append('\n')
                .append("driver=").append(base.getProperty("driver", "org.mariadb.jdbc.Driver")).append('\n');
        Files.writeString(configFile, text.toString(), StandardCharsets.UTF_8);
        System.setProperty(ItemStoreConfig.CONFIG_PATH_PROPERTY, configFile.toString());

        try (ItemStoreConfig config = ItemStoreConfig.loadConfigured().orElseThrow()) {
            config.jdbc().update("DELETE FROM user_item WHERE UserId = ?", 1L);
            config.jdbc().update("INSERT INTO user_item(UserId, ItemType, DefineId, Amount, UpdatedAtMs)"
                    + " VALUES(?, ?, ?, ?, ?)", 1L, ItemType.CURRENCY.storageName(), 1, 7L, 0L);

            // 通过 snapshotSource 读到 jdbc 写进去的行 —— 说明是同一个池（否则连接不同库）。
            SnapshotStore<Long, ItemSnapshot> snapshots = new SnapshotStore<>("user_item",
                    config.snapshotSource());
            SnapshotItemStore store = new SnapshotItemStore(snapshots);
            assertEquals(7L, store.read(1L, ItemType.CURRENCY).get(1).longValue());

            config.jdbc().update("DELETE FROM user_item WHERE UserId = ?", 1L);
            // 换一个新缓存（旧缓存里还留着刚读过的 7）：证明删除后从库读是空。
            SnapshotItemStore fresh = new SnapshotItemStore(new SnapshotStore<>("user_item",
                    config.snapshotSource()));
            assertTrue(fresh.read(1L, ItemType.CURRENCY).isEmpty());
        }
    }
}
