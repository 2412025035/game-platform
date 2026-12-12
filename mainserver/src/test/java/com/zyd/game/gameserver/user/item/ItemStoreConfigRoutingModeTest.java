package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import org.junit.After;
import org.junit.Test;

import com.zyd.game.gameserver.zone.config.UserDbRouteTable;

/**
 * {@link ItemStoreConfig} 的配置校验（纯配置，不连库）。
 *
 * <h2>为什么值得单独测</h2>
 * 这些错误配置都必须<b>启动期失败</b>，而不是静默退回单库：
 * <ul>
 *   <li>{@code dbGroup} 键已退出（2026-12-04）—— 静默忽略会让部署方以为还在按库组分片；</li>
 *   <li>{@code routingMode} 键已退出（2026-12-12）—— 同上，它描述部署形态，由组合根决定；</li>
 *   <li>生产（给了路由表来源）不允许再落到单库。</li>
 * </ul>
 * 这些都不会在运行期暴露成异常，只表现为「数据落到了不该去的库」。
 *
 * <h2>为什么不需要真库</h2>
 * 所有检查都发生在<b>建池之前</b>（{@code dbGroup} 的检查特意前移，就是为了不在配置已作废时
 * 先开一个池再扔掉）。所以这里只写临时 properties 文件，不触发任何连接。
 *
 * <h2>敏感性（1:1）</h2>
 * 去掉 {@code dbGroup} 的检查 → {@link #dbGroupKeyIsRejected()} 红；
 * 去掉 {@code routingMode} 的检查 → {@link #retiredRoutingModeKeyIsRejected()} 红。
 */
public class ItemStoreConfigRoutingModeTest {

    private static final String DUMMY_URL = "jdbc:mysql://127.0.0.1:3306/never_connected";

    private Path file;

    @After
    public void clearProperty() {
        System.clearProperty(ItemStoreConfig.CONFIG_PATH_PROPERTY);
        if (file != null) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
                // 临时文件删不掉不影响断言
            }
        }
    }

    @Test
    public void dbGroupKeyIsRejected() {
        IllegalStateException error = loadExpectingFailure("dbGroup=user");

        assertTrue("消息要说明玩家资产按区号前缀落库：" + error.getMessage(),
                error.getMessage().contains("user_z<originZoneId>"));
        assertTrue("消息要指出 dbGroup：" + error.getMessage(),
                error.getMessage().contains("dbGroup"));
    }

    @Test
    public void retiredRoutingModeKeyIsRejected() {
        IllegalStateException error = loadExpectingFailure("routingMode=zone-prefix");

        assertTrue("消息要带写的值：" + error.getMessage(), error.getMessage().contains("zone-prefix"));
        assertTrue("消息要指出 routingMode：" + error.getMessage(),
                error.getMessage().contains("routingMode"));
    }

    /**
     * 生产路径：给了路由表来源就固定分片，{@code url} 可以省。
     *
     * <p>它不连库：构造只建池对象，{@code ZoneUserShardRouter} 懒查库；
     * 关闭时释放池。断言的是「没有 url 也能装配成功」这一条。
     */
    @Test
    public void productionRoutesWithoutUrl() {
        try {
            file = Files.createTempFile("item-store-mode", ".properties");
            Files.writeString(file, "user=nobody\npassword=nothing\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("临时 properties 写不了", e);
        }
        System.setProperty(ItemStoreConfig.CONFIG_PATH_PROPERTY, file.toString());

        Optional<ItemStoreConfig> loaded = ItemStoreConfig.loadConfigured(UserDbRouteTable::empty);
        try {
            assertTrue("生产路径（有路由表来源）不需要 url", loaded.isPresent());
            try {
                loaded.orElseThrow().jdbc();
                fail("生产分片模式没有单库池：jdbc() 必须明确拒绝，而不是返回 null");
            } catch (IllegalStateException expected) {
                assertTrue("消息要说明没有单库连接：" + expected.getMessage(),
                        expected.getMessage().contains("url"));
            }
        } finally {
            loaded.ifPresent(ItemStoreConfig::close);
        }
    }

    /** 单库模式（无路由表来源）仍然要求 url。 */
    @Test
    public void singleModeRequiresUrl() {
        writeConfig("");
        file = writeWithoutUrl(file);
        System.setProperty(ItemStoreConfig.CONFIG_PATH_PROPERTY, file.toString());

        try {
            ItemStoreConfig.loadConfigured();
            fail("单库模式缺 url 必须抛：不能猜一个默认库");
        } catch (IllegalStateException expected) {
            assertTrue("消息要指出缺 url：" + expected.getMessage(), expected.getMessage().contains("url"));
        }
    }

    private IllegalStateException loadExpectingFailure(String extraLine) {
        writeConfig(extraLine);
        System.setProperty(ItemStoreConfig.CONFIG_PATH_PROPERTY, file.toString());
        try {
            ItemStoreConfig.loadConfigured().ifPresent(ItemStoreConfig::close);
            fail("这份配置必须被拒绝：" + extraLine);
            return null;
        } catch (IllegalStateException expected) {
            return expected;
        }
    }

    private void writeConfig(String extraLine) {
        try {
            file = Files.createTempFile("item-store-mode", ".properties");
            String text = "url=" + DUMMY_URL + "\n"
                    + "user=nobody\n"
                    + "password=nothing\n"
                    + extraLine + "\n";
            Files.writeString(file, text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("临时 properties 写不了", e);
        }
    }

    private Path writeWithoutUrl(Path previous) {
        try {
            Path withoutUrl = Files.createTempFile("item-store-nourl", ".properties");
            Files.writeString(withoutUrl, "user=nobody\npassword=nothing\n", StandardCharsets.UTF_8);
            Files.deleteIfExists(previous);
            return withoutUrl;
        } catch (IOException e) {
            throw new UncheckedIOException("临时 properties 写不了", e);
        }
    }
}
