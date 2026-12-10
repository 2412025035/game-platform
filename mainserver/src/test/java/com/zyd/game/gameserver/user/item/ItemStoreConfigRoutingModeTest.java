package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.After;
import org.junit.Test;

/**
 * {@link ItemStoreConfig} 的配置校验（纯配置，不连库）。
 *
 * <h2>为什么值得单独测</h2>
 * 三种错误配置都必须<b>启动期失败</b>，而不是静默退回单库：
 * <ul>
 *   <li>{@code dbGroup} 键已退出（2026-12-04）—— 静默忽略会让部署方以为还在按库组分片；</li>
 *   <li>{@code routingMode} 写错 —— 同上，退回单库后数据看起来完全正常；</li>
 *   <li>{@code zone-prefix} 但没给路由表来源 —— 只能靠抛。</li>
 * </ul>
 * 这三种都不会在运行期暴露成异常，只表现为「数据落到了不该去的库」。
 *
 * <h2>为什么不需要真库</h2>
 * 三个检查都发生在<b>建池之前</b>（{@code dbGroup} 的检查特意前移，就是为了不在配置已作废时
 * 先开一个池再扔掉）。所以这里只写临时 properties 文件，不触发任何连接。
 *
 * <h2>敏感性（1:1）</h2>
 * 去掉 {@code dbGroup} 的检查 → {@link #dbGroupKeyIsRejected()} 红。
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

        assertTrue("消息要指名改用 routingMode=zone-prefix：" + error.getMessage(),
                error.getMessage().contains("zone-prefix"));
        assertTrue("消息要指出 dbGroup 已退出：" + error.getMessage(),
                error.getMessage().contains("dbGroup"));
    }

    @Test
    public void unknownRoutingModeIsRejected() {
        IllegalStateException error = loadExpectingFailure("routingMode=bogus");

        assertTrue("消息要带写错的值：" + error.getMessage(), error.getMessage().contains("bogus"));
        assertTrue("消息要列出支持的模式：" + error.getMessage(),
                error.getMessage().contains("zone-prefix"));
    }

    @Test
    public void zonePrefixWithoutRouteTableSupplierIsRejected() {
        writeConfig("routingMode=zone-prefix");
        System.setProperty(ItemStoreConfig.CONFIG_PATH_PROPERTY, file.toString());

        try {
            ItemStoreConfig.loadConfigured();
            fail("zone-prefix 但没有路由表来源必须抛：否则启动后查不到任何玩家库");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("zone-prefix"));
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
}
