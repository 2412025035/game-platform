package com.zyd.game.gameserver.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.gameserver.config.tables.ConfigTablesInitial;
import com.zyd.game.gameserver.config.tables.ConfigTablesRuntime;
import com.zyd.game.gameserver.module.item.ItemConfigTables;
import com.zyd.game.gameserver.module.item.currency.CurrencyCatalog;

/**
 * {@code reload_tables} 的用例：能换快照、能只校验、落盘要显式、失败保留旧配置、zip 越界要拒绝。
 *
 * <p>这些断言对应四类真实事故：
 * <ul>
 *   <li>热更推了一份校验不过的产物 —— 必须<b>旧配置不动</b>；</li>
 *   <li>只换内存、运维以为落盘了 —— 重启回退，所以 persist 必须显式；</li>
 *   <li>zip 里带 {@code ../} —— 会把文件写到配置目录之外；</li>
 *   <li>换完之后查不到物品 —— 说明 replace 出现了「未装载」窗口。</li>
 * </ul>
 */
public class AdminHandler_ReloadTablesTest {

    /** 仓库里的真实产物（相对 mainserver 模块目录）。 */
    private static final Path REAL_PRODUCT = Path.of("..", "common_conf", "server");

    private String originalDir;

    @Before
    public void setUp() {
        originalDir = System.getProperty(ConfigTablesInitial.CONFIG_DIR_PROPERTY);
        System.clearProperty(ConfigTablesInitial.CONFIG_DIR_PROPERTY);
        System.clearProperty(ConfigTablesInitial.LEGACY_CONFIG_DIR_PROPERTY);
        ConfigTablesRuntime.install(new ConfigTablesInitial(List.of(ItemConfigTables.INSTANCE)));
    }

    @After
    public void tearDown() {
        ConfigTablesRuntime.uninstall();
        restore(ConfigTablesInitial.CONFIG_DIR_PROPERTY, originalDir);
        System.clearProperty(ConfigTablesInitial.LEGACY_CONFIG_DIR_PROPERTY);
    }

    @Test
    public void reloadsSnapshotWithoutPersist() {
        Capturing handler = new Capturing();
        handler.handleEvent(event(REAL_PRODUCT.toString()));

        assertEquals(handler.text, AdminResultCode.SUCCESS, handler.resultCode);
        assertTrue("要回快照标识与行数：" + handler.text,
                handler.text.contains("snapshot=") && handler.text.contains("currency 188 行"));
        assertTrue("没加 persist 要明确说「重启会回退」：" + handler.text,
                handler.text.contains("未落盘"));
        assertNotNull("换完必须能查到定义（不能出现未装载窗口）", CurrencyCatalog.get(1101001L));
        assertEquals("铜钱", CurrencyCatalog.get(1101001L).name());
    }

    @Test
    public void checkOnlyDoesNotChangeAnything() {
        Capturing handler = new Capturing();
        handler.handleEvent(event(AdminHandler_ReloadTables.ARG_CHECK, REAL_PRODUCT.toString()));

        assertEquals(handler.text, AdminResultCode.SUCCESS, handler.resultCode);
        assertTrue("check 要说明「未生效」：" + handler.text, handler.text.contains("校验通过（未生效）"));
    }

    @Test
    public void missingArgumentRepliesUsage() {
        Capturing handler = new Capturing();
        handler.handleEvent(event());

        assertEquals(AdminResultCode.EXECUTE_FAIL, handler.resultCode);
        assertTrue(handler.text, handler.text.contains("用法：reload_tables"));
    }

    @Test
    public void brokenProductKeepsOldConfig() throws IOException {
        // 先装一份好的，再推一份坏的 —— 坏的那份必须被拒绝，好的保持不变。
        new Capturing().handleEvent(event(REAL_PRODUCT.toString()));
        assertEquals("铜钱", CurrencyCatalog.get(1101001L).name());

        Path broken = Files.createTempDirectory("broken-product-");
        Files.writeString(broken.resolve("item_tbcurrency.json"), "[]", StandardCharsets.UTF_8);

        Capturing handler = new Capturing();
        handler.handleEvent(event(broken.toString()));

        assertEquals(AdminResultCode.EXECUTE_FAIL, handler.resultCode);
        assertEquals("失败后旧配置必须还在", "铜钱", CurrencyCatalog.get(1101001L).name());
    }

    @Test
    public void persistCopiesToConfiguredDir() throws IOException {
        Path live = Files.createTempDirectory("live-config-");
        System.setProperty(ConfigTablesInitial.CONFIG_DIR_PROPERTY, live.toString());

        Capturing handler = new Capturing();
        handler.handleEvent(event(REAL_PRODUCT.toString(), AdminHandler_ReloadTables.ARG_PERSIST));

        assertEquals(handler.text, AdminResultCode.SUCCESS, handler.resultCode);
        assertTrue("落盘后 manifest 必须在：" + handler.text,
                Files.isRegularFile(live.resolve("manifest.jsonl")));
        assertTrue(Files.isRegularFile(live.resolve("item_tbcurrency.json")));
        assertEquals("铜钱", CurrencyCatalog.get(1101001L).name());
    }

    @Test
    public void zipPathTraversalIsRejected() throws IOException {
        Path zip = Files.createTempFile("evil-", ".zip");
        try (OutputStream out = Files.newOutputStream(zip);
             ZipOutputStream zos = new ZipOutputStream(out)) {
            zos.putNextEntry(new ZipEntry("../../escaped.txt"));
            zos.write("x".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        Path target = Files.createTempDirectory("unzip-target-");
        try {
            AdminHandler_ReloadTables.unzip(zip, target);
            fail("zip 里的 ../ 必须被拒绝");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("越界路径"));
        }
    }

    // ------------------------------------------------------------------ 样例

    private static AdminRequestEvent event(String... cmdArgs) {
        Session session = (Session) Proxy.newProxyInstance(
                AdminHandler_ReloadTablesTest.class.getClassLoader(),
                new Class<?>[] {Session.class}, (proxy, method, args) -> null);
        return new AdminRequestEvent(session, "gm", AdminHandler_ReloadTables.COMMAND, cmdArgs);
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    /** 截获应答（{@code sendAdminResponse} 不是 final 就是为了这个）。 */
    private static final class Capturing extends AdminHandler_ReloadTables {

        private int resultCode = Integer.MIN_VALUE;

        private String text;

        private Capturing() {
            super("test");
        }

        @Override
        protected void sendAdminResponse(int resultCode, String resultDescription, Session session) {
            this.resultCode = resultCode;
            this.text = resultDescription;
        }
    }
}
