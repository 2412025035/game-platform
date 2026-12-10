package com.zyd.game.gameserver.config;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * {@link AppConfig} 的装载语义守卫（<b>不需要外部依赖</b>，默认构建里跑）。
 *
 * <p>这里锁的是「与外部侧一致」的四条行为，每一条都对应一个反编译核对过的结论
 * （{@code MSConfig} / {@code KeyValueBatchConfig} / {@code XmlHelper}）：
 * <ol>
 *   <li>两个文件都收，{@code msConfig.xml} 在前 → 重复键以它为准；</li>
 *   <li>同一个文件里的多个 {@code <KeyValueBatch>} 都收；</li>
 *   <li>只收纯文本元素（有子元素的、空的都跳过），值去首尾空白；</li>
 *   <li>缺文件 / XML 非法在<b>启动期</b>失败并指名文件与系统属性。</li>
 * </ol>
 *
 * <p>为什么第 1 条要专门测：把优先级弄反不会报错，只会让某个键静默取到另一份文件的值
 * —— 例如 {@code OfflineUserCacheSize} 只在 {@code msConfig.xml} 里，反过来写就变成「缺键」。
 *
 * <p><b>与真实配置的等价性</b>不在这里测，见 {@code AppConfigEquivalenceTest}（用外部侧
 * {@code MSConfig} 当判据）。这里只测解析语义，所以断言里全是造出来的键名。
 */
public class AppConfigTest {

    private String previousConfigPath;

    private String previousWorkspaceConfigPath;

    private Path root;

    @Before
    public void setUp() throws IOException {
        previousConfigPath = System.getProperty(AppConfig.CONFIG_PATH_PROPERTY);
        previousWorkspaceConfigPath = System.getProperty(AppConfig.WORKSPACE_CONFIG_PATH_PROPERTY);
        root = Files.createTempDirectory("app-config-test");
    }

    @After
    public void tearDown() throws IOException {
        restore(AppConfig.CONFIG_PATH_PROPERTY, previousConfigPath);
        restore(AppConfig.WORKSPACE_CONFIG_PATH_PROPERTY, previousWorkspaceConfigPath);
        // 丢掉指向临时目录的快照：同一个 JVM 里的后续用例不该看到本类造出来的键。
        AppConfig.reset();
        deleteRecursively(root);
    }

    @Test
    public void mergesBothFilesAndKeepsFirstOccurrence() throws IOException {
        use("""
                <?xml version="1.0" encoding="UTF-8"?>
                <msConfig>
                    <KeyValueBatch>
                        <OnlyInConfig>config</OnlyInConfig>
                        <Both>fromConfig</Both>
                    </KeyValueBatch>
                </msConfig>
                """, """
                <?xml version="1.0" encoding="UTF-8"?>
                <msWorkspaceConfig>
                    <KeyValueBatch>
                        <OnlyInWorkspace>  workspace  </OnlyInWorkspace>
                        <Both>fromWorkspace</Both>
                    </KeyValueBatch>
                </msWorkspaceConfig>
                """);

        assertEquals("config", AppConfig.get("OnlyInConfig"));
        assertEquals("workspace 文件里的键也要收到", "workspace", AppConfig.get("OnlyInWorkspace"));
        assertEquals("重复键以 msConfig.xml 为准（外部侧把 workspace 追加在后面）", "fromConfig", AppConfig.get("Both"));
        assertNull("缺键返回 null，不造默认值", AppConfig.get("NoSuchKey"));
    }

    @Test
    public void collectsEveryKeyValueBatchAndSkipsNonTextOnlyElements() throws IOException {
        use("""
                <?xml version="1.0" encoding="UTF-8"?>
                <msConfig>
                    <KeyValueBatch>
                        <First>1</First>
                        <Nested><Inner>2</Inner></Nested>
                        <Empty></Empty>
                        <WithComment><!-- note -->3</WithComment>
                        <WithPi><?pi x?>4</WithPi>
                        <Cdata><![CDATA[ cdata  value ]]></Cdata>
                        <Spaces>  a   b	 c  </Spaces>
                        <Dup>first</Dup>
                        <Dup>second</Dup>
                    </KeyValueBatch>
                    <KeyValueBatch>
                        <Second>2</Second>
                    </KeyValueBatch>
                </msConfig>
                """, """
                <?xml version="1.0" encoding="UTF-8"?>
                <msWorkspaceConfig/>
                """);

        assertEquals("1", AppConfig.get("First"));
        assertEquals("同一个文件里的第二个 KeyValueBatch 也要收", "2", AppConfig.get("Second"));
        assertNull("有子元素的元素不是纯文本元素", AppConfig.get("Nested"));
        // 以下三条是 dom4j isTextOnly() 的实际语义（不是「跳过」）：空元素与 CDATA 都算纯文本，
        // 注释也算纯文本但它对 getText() 贡献空串。旧写法把这三条全判成「跳过」，与外部侧不一致。
        assertEquals("空元素在外部侧是存在的键、值为空串（跳过它等于把「配成空」变成「没配」）",
                "", AppConfig.get("Empty"));
        assertEquals("注释不贡献文本，但元素整体仍算纯文本", "3", AppConfig.get("WithComment"));
        assertEquals("CDATA 算纯文本，文本要拼进来", "cdata value", AppConfig.get("Cdata"));
        assertEquals("getTextTrim 会把内部连续空白压成一个空格（不只是去首尾）",
                "a b c", AppConfig.get("Spaces"));
        assertNull("ProcessingInstruction 让 isTextOnly() 为 false，整条跳过", AppConfig.get("WithPi"));
        assertEquals("同键先到先得", "first", AppConfig.get("Dup"));
    }

    @Test
    public void typedGettersFallBackToDefaults() throws IOException {
        use("""
                <?xml version="1.0" encoding="UTF-8"?>
                <msConfig>
                    <KeyValueBatch>
                        <Port>60221</Port>
                        <Expired>28800000</Expired>
                        <Enabled>true</Enabled>
                        <Blank></Blank>
                        <BadInt>12abc</BadInt>
                        <BadLong>12abc</BadLong>
                    </KeyValueBatch>
                </msConfig>
                """, """
                <?xml version="1.0" encoding="UTF-8"?>
                <msWorkspaceConfig/>
                """);

        assertEquals(60221, AppConfig.getInt("Port", -1));
        assertEquals(28800000L, AppConfig.getLong("Expired", -1L));
        assertTrue(AppConfig.getBoolean("Enabled", false));
        assertEquals("缺键用默认值", -1, AppConfig.getInt("Missing", -1));
        assertEquals("缺键用默认值", -1L, AppConfig.getLong("Missing", -1L));
        // 空元素在外部侧是「键存在、值为空串」，所以布尔取 false 而不是默认值；
        // 整数则与外部侧一样直接抛（Integer.parseInt("") 的异常，不是静默退回默认值）。
        assertEquals("空值不退回默认值（与外部侧 getBooleanValueByKey 一致）",
                false, AppConfig.getBoolean("Blank", true));
        assertThrowsNumberFormatException(() -> AppConfig.getInt("Blank", 7));
        assertThrowsNumberFormatException(() -> AppConfig.getInt("BadInt", 7));
        assertThrowsNumberFormatException(() -> AppConfig.getLong("BadLong", 7L));
    }

    @Test
    public void reloadFailureKeepsPreviousSnapshot() throws IOException {
        use("""
                <?xml version="1.0" encoding="UTF-8"?>
                <msConfig><KeyValueBatch><A>1</A></KeyValueBatch></msConfig>
                """, """
                <?xml version="1.0" encoding="UTF-8"?>
                <msWorkspaceConfig/>
                """);
        assertEquals("1", AppConfig.get("A"));

        // 指向不存在的目录：reload 必须抛（启动期失败），但旧快照不能被清掉 ——
        // 否则「一次配置重读失败」会变成「进程里所有配置读不到」，而且要到业务分支才炸。
        System.setProperty(AppConfig.CONFIG_PATH_PROPERTY, root.resolve("absent").toString());
        System.setProperty(AppConfig.WORKSPACE_CONFIG_PATH_PROPERTY, root.resolve("absent").toString());
        try {
            AppConfig.reload();
            fail("reload 失败必须抛出");
        } catch (IllegalStateException expected) {
            // 期望：抛
        }
        assertEquals("reload 失败后旧快照必须保持不动", "1", AppConfig.get("A"));
    }

    @Test
    public void snapshotIsStableUntilReload() throws IOException {
        use("""
                <?xml version="1.0" encoding="UTF-8"?>
                <msConfig><KeyValueBatch><A>1</A></KeyValueBatch></msConfig>
                """, """
                <?xml version="1.0" encoding="UTF-8"?>
                <msWorkspaceConfig/>
                """);
        assertEquals("1", AppConfig.get("A"));

        // 只改磁盘、不 reload：读到的必须还是旧快照（快照是进程级的，不是每次读都解析文件）。
        Files.writeString(root.resolve(AppConfig.CONFIG_FILE_NAME),
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<msConfig><KeyValueBatch><A>2</A></KeyValueBatch></msConfig>\n",
                StandardCharsets.UTF_8);
        assertEquals("未 reload 前必须读到旧快照（否则每次 get 都在解析 XML，且换目录的时序会漂）",
                "1", AppConfig.get("A"));

        AppConfig.reload();
        assertEquals("reload 之后必须看到新值", "2", AppConfig.get("A"));
    }

    private static void assertThrowsNumberFormatException(Runnable action) {
        try {
            action.run();
            fail("值不是数字时必须抛 NumberFormatException，不能静默退回默认值");
        } catch (NumberFormatException expected) {
            // 期望
        }
    }

    @Test
    public void reloadPicksUpChangedConfigDirectory() throws IOException {
        use("""
                <?xml version="1.0" encoding="UTF-8"?>
                <msConfig><KeyValueBatch><A>1</A></KeyValueBatch></msConfig>
                """, """
                <?xml version="1.0" encoding="UTF-8"?>
                <msWorkspaceConfig/>
                """);
        assertEquals("1", AppConfig.get("A"));

        Path second = Files.createDirectories(root.resolve("second"));
        Files.writeString(second.resolve(AppConfig.CONFIG_FILE_NAME),
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<msConfig><KeyValueBatch><A>2</A></KeyValueBatch></msConfig>\n",
                StandardCharsets.UTF_8);
        Files.writeString(second.resolve(AppConfig.WORKSPACE_CONFIG_FILE_NAME),
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<msWorkspaceConfig/>\n", StandardCharsets.UTF_8);
        System.setProperty(AppConfig.CONFIG_PATH_PROPERTY, second.toString());
        System.setProperty(AppConfig.WORKSPACE_CONFIG_PATH_PROPERTY, second.toString());
        AppConfig.reload();

        assertEquals("换配置目录后必须重读：同一个 JVM 里第二个夹具不能沿用上一个夹具的值",
                "2", AppConfig.get("A"));
    }

    @Test
    public void missingConfigFileFailsLoudly() {
        Path absent = root.resolve("absent");
        System.setProperty(AppConfig.CONFIG_PATH_PROPERTY, absent.toString());
        System.setProperty(AppConfig.WORKSPACE_CONFIG_PATH_PROPERTY, absent.toString());
        try {
            AppConfig.reload();
            fail("配置文件不存在时必须在启动期失败，不能静默返回空配置");
        } catch (IllegalStateException expected) {
            String message = expected.getMessage();
            assertTrue("报错要指名文件：" + message, message.contains(AppConfig.CONFIG_FILE_NAME));
            assertTrue("报错要指名系统属性：" + message, message.contains(AppConfig.CONFIG_PATH_PROPERTY));
        }
    }

    @Test
    public void malformedXmlFailsLoudly() throws IOException {
        Files.writeString(root.resolve(AppConfig.CONFIG_FILE_NAME), "<msConfig><KeyValueBatch>",
                StandardCharsets.UTF_8);
        Files.writeString(root.resolve(AppConfig.WORKSPACE_CONFIG_FILE_NAME), "<msWorkspaceConfig/>",
                StandardCharsets.UTF_8);
        System.setProperty(AppConfig.CONFIG_PATH_PROPERTY, root.toString());
        System.setProperty(AppConfig.WORKSPACE_CONFIG_PATH_PROPERTY, root.toString());
        try {
            AppConfig.reload();
            fail("XML 非法时必须在启动期失败");
        } catch (IllegalStateException expected) {
            assertTrue("报错要指名文件：" + expected.getMessage(),
                    expected.getMessage().contains(AppConfig.CONFIG_FILE_NAME));
        }
    }

    @Test
    public void classpathDirectoryLoadsBundledFiles() {
        System.setProperty(AppConfig.CONFIG_PATH_PROPERTY, AppConfig.CLASSPATH_PREFIX + "mainserver-config/");
        System.setProperty(AppConfig.WORKSPACE_CONFIG_PATH_PROPERTY,
                AppConfig.CLASSPATH_PREFIX + "mainserver-config/");
        AppConfig.reload();

        assertEquals("127.0.0.1", AppConfig.get("Host"));
        assertEquals("1", AppConfig.get("NodeId"));
        assertEquals("jdbc:mysql://127.0.0.1:3306/resource?permitMysqlScheme=true",
                AppConfig.get("Resource_URL"));
    }

    @Test
    public void missingClasspathResourceNamesTheResource() {
        System.setProperty(AppConfig.CONFIG_PATH_PROPERTY, AppConfig.CLASSPATH_PREFIX + "no-such-dir/");
        System.setProperty(AppConfig.WORKSPACE_CONFIG_PATH_PROPERTY, AppConfig.CLASSPATH_PREFIX + "no-such-dir/");
        try {
            AppConfig.reload();
            fail("classpath 上没有配置文件时必须在启动期失败");
        } catch (IllegalStateException expected) {
            String message = expected.getMessage();
            assertTrue("报错要指名资源：" + message, message.contains("classpath:no-such-dir/" + AppConfig.CONFIG_FILE_NAME));
            assertTrue("报错要指名系统属性：" + message, message.contains(AppConfig.CONFIG_PATH_PROPERTY));
        }
    }

    private void use(String configXml, String workspaceXml) throws IOException {
        Files.writeString(root.resolve(AppConfig.CONFIG_FILE_NAME), configXml, StandardCharsets.UTF_8);
        Files.writeString(root.resolve(AppConfig.WORKSPACE_CONFIG_FILE_NAME), workspaceXml, StandardCharsets.UTF_8);
        System.setProperty(AppConfig.CONFIG_PATH_PROPERTY, root.toString());
        System.setProperty(AppConfig.WORKSPACE_CONFIG_PATH_PROPERTY, root.toString());
        AppConfig.reload();
    }

    private static void restore(String property, String previousValue) {
        if (previousValue == null) {
            System.clearProperty(property);
        } else {
            System.setProperty(property, previousValue);
        }
    }

    private static void deleteRecursively(Path directory) throws IOException {
        if (directory == null || !Files.exists(directory)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 临时目录删不干净不影响结论：它是 java.io.tmpdir 下的随机目录。
                }
            });
        }
    }
}
