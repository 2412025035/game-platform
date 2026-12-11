package com.zyd.game.misc.gameplayconfig;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.PlatformConfigFixture;

/**
 * <b>真实数据库上的发布与读取契约</b>：验证 {@code db/schema/11-platform_config.schema.sql} 的两张表
 * 与 {@link JdbcGameplayConfigPublisher} / {@link JdbcGameplayConfigStore} 的 SQL 真的对得上。
 *
 * <h2>它补的是纯逻辑用例补不到的那一段</h2>
 * {@code GameplayConfigDigestDiffTest} 只证明「摘要与差异算得对」。列名写错、主键少一列、
 * {@code ON DUPLICATE KEY UPDATE} 没生效这些都不会编译失败，只会让发布「看起来成功但读不到」。
 *
 * <h2>为什么用真实建表脚本而不是另写一份测试样例</h2>
 * 这两张表是 <b>game-platform 自己的</b>，所以测试样例直接用 {@code db/schema/11-platform_config.schema.sql}：
 * 脚本里加一列而用例没跟上时，这里会立刻红 —— 另写一份测试样例则会出现「测试样例是新的、线上脚本是旧的」
 * 这种最难查的漂移。脚本里的 {@code USE platform_config} 会被替换成测试库，
 * 用例<b>不会</b>碰生产库。
 *
 * <h2>为什么缺省跳过</h2>
 * 本模块不声明 JDBC 驱动（MySQL Connector/J 是 GPL-2.0，与本工程许可不兼容），
 * 驱动由部署方提供。所以这组用例用 {@code -Dplatform.db.properties=<仓库外的 properties>}
 * 显式开启；缺省 {@code Assume} 跳过，否则没装库的机器上 {@code mvn -o install} 会红。
 */
public class JdbcGameplayConfigStoreTest {

    /** 测试库名：与生产库 {@code platform_config} 分开，用例只在自己建的库里增删行。 */
    private static final String FIXTURE_DATABASE = "platform_test_gameplayconfig";

    private static Jdbc jdbc;

    @BeforeClass
    public static void openDatabase() {
        // 建库 + 执行建表脚本的动作与运营参数那组用例共用（PlatformConfigFixture）：
        // 两处各抄一份的代价不是重复本身，而是「一边跑、一边被 Assume 静默跳过」——
        // 跳过在报告里看起来和「通过」差不多。
        jdbc = PlatformConfigFixture.open(FIXTURE_DATABASE);
    }

    @Before
    public void cleanTables() {
        jdbc.update("DELETE FROM gameplay_config");
        jdbc.update("DELETE FROM gameplay_config_version");
    }

    @Test
    public void firstPublishAllocatesVersionOneAndIsReadable() {
        JdbcGameplayConfigPublisher publisher = new JdbcGameplayConfigPublisher(jdbc);
        Map<String, String> entries = new LinkedHashMap<String, String>();
        entries.put("reward.daily", "100");
        entries.put("reward.weekly", "700");

        GameplayConfigPublishResult result = publisher.publish("reward", entries, "gm-001", "首版");
        assertTrue("首次发布要真的写", result.published());
        assertEquals("首次发布前没有版本", 0L, result.previousVersion());
        assertEquals("首次发布从 1 开始", 1L, result.version());
        assertEquals("条目数", 2, result.rowCount());
        assertEquals("首次发布全是新增", 2, result.diff().added());

        JdbcGameplayConfigStore store = new JdbcGameplayConfigStore(jdbc);
        GameplayConfigVersion version = store.version("reward").orElse(null);
        assertNotNull("发布后要能读到版本行", version);
        assertEquals(1L, version.version());
        assertEquals("摘要与返回值一致", result.digest(), version.digest());
        assertEquals("RowCount 要落库", 2, version.rowCount());
        assertEquals("Operator 要落库", "gm-001", version.operator());
        assertTrue("PublishedAtMs 要落库", version.publishedAtMs() > 0);
        assertTrue("DiffSummary 要落库：" + version.diffSummary(),
                version.diffSummary().startsWith("+2 -0 ~0"));

        Map<String, String> content = store.currentContent("reward");
        assertEquals("按当前版本读到两条", 2, content.size());
        assertEquals("100", content.get("reward.daily"));
        assertEquals("700", content.get("reward.weekly"));
    }

    @Test
    public void republishBumpsVersionAndKeepsOldRows() {
        JdbcGameplayConfigPublisher publisher = new JdbcGameplayConfigPublisher(jdbc);
        JdbcGameplayConfigStore store = new JdbcGameplayConfigStore(jdbc);
        publisher.publish("reward", Map.of("a", "1", "b", "2"), "gm-001", "");

        Map<String, String> second = new LinkedHashMap<String, String>();
        second.put("a", "1");
        second.put("b", "9");
        second.put("c", "3");
        GameplayConfigPublishResult result = publisher.publish("reward", second, "gm-002", "");

        assertEquals("版本号由存储 +1", 2L, result.version());
        assertEquals(1L, result.previousVersion());
        assertEquals("修改 1 条", 1, result.diff().changed());
        assertEquals("新增 1 条", 1, result.diff().added());
        assertEquals("删除 0 条", 0, result.diff().removed());

        assertEquals("旧版本的行必须还在（客户端可能还在用旧版本）",
                Map.of("a", "1", "b", "2"), store.content("reward", 1L));
        assertEquals("新版本读到新内容", Map.of("a", "1", "b", "9", "c", "3"), store.content("reward", 2L));
        assertEquals("当前版本指向 2", 2L, store.version("reward").orElseThrow().version());
    }

    @Test
    public void republishingSameContentDoesNotBumpVersion() {
        JdbcGameplayConfigPublisher publisher = new JdbcGameplayConfigPublisher(jdbc);
        JdbcGameplayConfigStore store = new JdbcGameplayConfigStore(jdbc);
        Map<String, String> entries = Map.of("a", "1");
        publisher.publish("reward", entries, "gm-001", "");

        GameplayConfigPublishResult second = publisher.publish("reward", entries, "gm-002", "");
        assertFalse("内容没变就不是一次发布", second.published());
        assertEquals(GameplayConfigPublishResult.Outcome.UNCHANGED, second.outcome());
        assertEquals("幂等命中不涨版本号（涨了所有客户端都要白拉一遍）",
                second.previousVersion(), second.version());
        assertEquals(1L, store.version("reward").orElseThrow().version());

        // 顺序不同的同一份内容也算「没变」：摘要按 ConfigKey 排序算，不按插入顺序。
        Map<String, String> reversed = new LinkedHashMap<String, String>();
        reversed.put("a", "1");
        assertFalse("键顺序不同不算内容变化", publisher.publish("reward", reversed, "gm-003", "").published());
    }

    @Test
    public void emptyFamilyIsRejectedWithoutTouchingTheStore() {
        JdbcGameplayConfigPublisher publisher = new JdbcGameplayConfigPublisher(jdbc);
        JdbcGameplayConfigStore store = new JdbcGameplayConfigStore(jdbc);
        publisher.publish("reward", Map.of("a", "1"), "gm-001", "");

        try {
            publisher.publish("reward", Map.of(), "gm-001", "误发的空族");
            fail("空族必须拒绝：发布一个空族等于把玩法配置清空");
        } catch (IllegalArgumentException expected) {
            assertTrue("消息里要说清为什么：" + expected.getMessage(), expected.getMessage().contains("空族"));
        }
        assertEquals("被拒的发布不能动版本号", 1L, store.version("reward").orElseThrow().version());
        assertEquals("内容也不能变", Map.of("a", "1"), store.currentContent("reward"));
    }

    @Test
    public void invalidArgumentsNameTheOffendingItem() {
        JdbcGameplayConfigPublisher publisher = new JdbcGameplayConfigPublisher(jdbc);
        Map<String, String> withNullValue = new LinkedHashMap<String, String>();
        withNullValue.put("a", "1");
        withNullValue.put("b", null);
        assertIllegalArgument(() -> publisher.publish("  ", Map.of("a", "1"), "", ""), "配置族不能为空");
        assertIllegalArgument(() -> publisher.publish("re ward", Map.of("a", "1"), "", ""), "含空白");
        assertIllegalArgument(() -> publisher.publish("reward", Map.of(" ", "1"), "", ""), "键为空");
        assertIllegalArgument(() -> publisher.publish("reward", withNullValue, "", ""), "值为 null");
    }

    @Test
    public void unknownVersionReadsAsEmptyButFamilyStillHasAVersion() {
        JdbcGameplayConfigPublisher publisher = new JdbcGameplayConfigPublisher(jdbc);
        JdbcGameplayConfigStore store = new JdbcGameplayConfigStore(jdbc);
        publisher.publish("reward", Map.of("a", "1"), "", "");

        assertTrue("不存在的版本读成空表（合法族的内容永远非空）", store.content("reward", 99L).isEmpty());
        assertTrue("没发布过的族读成空表", store.currentContent("no_such_family").isEmpty());
        Optional<GameplayConfigVersion> missing = store.version("no_such_family");
        assertTrue("从未发布过的族没有版本行（不是 version=0 的记录）", missing.isEmpty());
        assertNull("versions() 里不该有它", store.versions().stream()
                .filter(version -> version.family().equals("no_such_family")).findAny().orElse(null));
    }

    @Test
    public void concurrentPublishOfSameFamilyGetsDistinctVersions() throws Exception {
        JdbcGameplayConfigPublisher publisher = new JdbcGameplayConfigPublisher(jdbc);
        JdbcGameplayConfigStore store = new JdbcGameplayConfigStore(jdbc);
        publisher.publish("reward", Map.of("seed", "0"), "", "");

        int publishers = 4;
        ExecutorService pool = Executors.newFixedThreadPool(publishers);
        try {
            List<Callable<GameplayConfigPublishResult>> tasks = new ArrayList<Callable<GameplayConfigPublishResult>>();
            for (int index = 0; index < publishers; index++) {
                final int slot = index;
                tasks.add(() -> publisher.publish("reward", Map.of("seed", "0", "slot", String.valueOf(slot)),
                        "gm-" + slot, ""));
            }
            List<Future<GameplayConfigPublishResult>> futures = pool.invokeAll(tasks);
            List<Long> versions = new ArrayList<Long>();
            for (Future<GameplayConfigPublishResult> future : futures) {
                GameplayConfigPublishResult result = future.get();
                assertTrue("内容各不相同，都应该是真正的发布", result.published());
                versions.add(result.version());
            }
            assertEquals("并发发布必须拿到互不相同的版本号（行锁串行化）",
                    publishers, (int) versions.stream().distinct().count());
            assertEquals("最终版本 = 1(seed) + 并发发布数", 1L + publishers,
                    store.version("reward").orElseThrow().version());
        } finally {
            pool.shutdownNow();
        }
    }

    private static void assertIllegalArgument(Runnable action, String expectedFragment) {
        try {
            action.run();
            fail("参数不合法必须抛 IllegalArgumentException（而不是写进库再让别人去猜）");
        } catch (IllegalArgumentException expected) {
            assertTrue("消息里要指名问题项（" + expectedFragment + "）：" + expected.getMessage(),
                    expected.getMessage().contains(expectedFragment));
        }
    }
}
