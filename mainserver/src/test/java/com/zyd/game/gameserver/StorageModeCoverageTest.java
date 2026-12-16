package com.zyd.game.gameserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.misc.storage.PlatformWriteModes;
import com.zyd.game.misc.storage.TableWritePolicy;
import com.zyd.game.misc.storage.WriteMode;
import com.zyd.game.misc.storage.WriteModeGuard;
import com.zyd.game.misc.storage.WriteSemantics;
import com.zyd.game.misc.storage.snapshot.SnapshotEntry;
import com.zyd.game.misc.storage.snapshot.SnapshotSource;
import com.zyd.game.misc.storage.snapshot.SnapshotStore;

/**
 * <b>写模式声明与 schema 的双向覆盖</b>：schema 里每张平台表都必须登记，登记的每张表也必须在 schema 里。
 *
 * <h2>为什么是双向</h2>
 * 只查「schema → 登记」会漏掉「表被删了、声明还留着」：那份声明会让人以为某张不存在的表
 * 还有写模式，而真正新增的表可能因为名字写错而没人发现。两个方向一起查，才叫「清单与结构一致」。
 *
 * <h2>为什么还要断言具体模式</h2>
 * 「已登记」不等于「登记对了」。把 {@code user_item} 从 SNAPSHOT 改成 IMMEDIATE 也能过覆盖检查，
 * 但那会让每笔物品操作多一次数据库往返 —— 所以关键表另有一张期望表（golden）。
 */
public class StorageModeCoverageTest {

    private static final Pattern CREATE_TABLE = Pattern.compile(
            "CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?`([^`]+)`", Pattern.CASE_INSENSITIVE);

    @Before
    public void setUp() {
        TableWritePolicy.resetForTests();
        PlatformWriteModes.registerAll();
    }

    @After
    public void tearDown() {
        TableWritePolicy.resetForTests();
    }

    @Test
    public void everySchemaTableIsRegisteredAndViceVersa() throws IOException {
        Set<String> schemaTables = schemaTables();
        // 不写死具体表数：每次加表都要改一个魔数，而「魔数没改」和「漏登记」的报错长得一样。
        // 真正的判据是下面的双向集合相等；这里只挡「解析器失效导致一张表都没扫到」。
        assertTrue("schema 解析出的表太少（" + schemaTables.size() + "）：先确认 db/schema 的文件前缀与建表语句写法",
                schemaTables.size() >= 20);

        Set<String> declared = new LinkedHashSet<>();
        for (TableWritePolicy policy : TableWritePolicy.all()) {
            declared.add(policy.table());
        }
        assertEquals("schema 与声明必须一一对应：多一张表没登记，或少了一张已删表的声明",
                schemaTables, declared);
    }

    @Test
    public void keyTablesKeepTheirIntendedMode() {
        Map<String, WriteMode> expected = new LinkedHashMap<>();
        expected.put("user_item", WriteMode.SNAPSHOT);
        expected.put("user_item_ledger", WriteMode.APPEND_ONLY);
        expected.put("user_item_command", WriteMode.APPEND_ONLY);
        expected.put("user_mail", WriteMode.IMMEDIATE);
        expected.put("config_param", WriteMode.IMMEDIATE);
        expected.put("warzone_rule", WriteMode.IMMEDIATE);
        expected.put("gm_item_command", WriteMode.IMMEDIATE);
        // 2026-12-14 GM 审批：规则整表重写、改完立刻生效；审批证据只增不改。
        expected.put("gm_approval_rule", WriteMode.IMMEDIATE);
        expected.put("gm_item_approval", WriteMode.APPEND_ONLY);
        // 2026-12-08：actor 额度扩容记录 —— 游戏服写、GM 只读，只追加不更新。
        expected.put("actor_permit_expansion_log", WriteMode.APPEND_ONLY);
        // 2026-12-07 承载分片（跨服外层）：租约与承载方案必须立刻跨进程可见 ——
        // 延迟刷会让「刚接管的节点读不到自己的租约」「旧主还以为自己拥有该组」成为可能。
        expected.put("cross_node_registry", WriteMode.IMMEDIATE);
        expected.put("cross_placement_policy", WriteMode.IMMEDIATE);
        expected.put("cross_placement_revision", WriteMode.IMMEDIATE);
        expected.put("cross_placement_publication", WriteMode.IMMEDIATE);
        expected.put("cross_placement_group", WriteMode.IMMEDIATE);
        expected.put("cross_shard_lease", WriteMode.IMMEDIATE);
        // actor_permit_expansion_log 由 actor 侧登记为 APPEND_ONLY（并发改动），不在这里重复断言。
        for (Map.Entry<String, WriteMode> entry : expected.entrySet()) {
            assertEquals("表 " + entry.getKey() + " 的写模式被改了：它会改变写入延迟与崩溃窗口",
                    entry.getValue(), TableWritePolicy.of(entry.getKey()).mode());
        }
        assertEquals(WriteSemantics.ABSOLUTE, TableWritePolicy.of("user_item").semantics());
        assertEquals(WriteSemantics.APPEND, TableWritePolicy.of("user_item_ledger").semantics());
        assertEquals(WriteSemantics.APPEND, TableWritePolicy.of("gm_audit_log").semantics());
    }

    @Test
    public void snapshotStoreRefusesAnImmediateTable() {
        try {
            new SnapshotStore<>("user_mail", new NoopSource());
            fail("把立即写的表接进快照缓存必须在构造期失败");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("user_mail"));
            assertTrue(expected.getMessage().contains("IMMEDIATE"));
        }
    }

    @Test
    public void guardAcceptsTheDeclaredMode() {
        WriteModeGuard.require("user_item", WriteMode.SNAPSHOT);
        WriteModeGuard.require("user_mail", WriteMode.IMMEDIATE);
        assertNotNull(TableWritePolicy.find("user_item_command").orElse(null));
    }

    private static Set<String> schemaTables() throws IOException {
        Path schema = schemaDirectory();
        Set<String> tables = new LinkedHashSet<>();
        for (String prefix : new String[] {"10-", "11-", "13-", "20-"}) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(schema, prefix + "*.sql")) {
                for (Path file : stream) {
                    String text = Files.readString(file, StandardCharsets.UTF_8);
                    Matcher matcher = CREATE_TABLE.matcher(text);
                    while (matcher.find()) {
                        tables.add(matcher.group(1));
                    }
                }
            }
        }
        return tables;
    }

    private static Path schemaDirectory() {
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        for (Path candidate : new Path[] {cwd.resolve("db").resolve("schema"),
                cwd.resolve("..").resolve("db").resolve("schema")}) {
            if (Files.isDirectory(candidate)) {
                return candidate.normalize();
            }
        }
        throw new IllegalStateException("找不到 db/schema（从 " + cwd + " 向上找了一层）："
                + "本用例必须在仓库的 mainserver 模块下运行，或让 game-platform 与 db 保持同级");
    }

    /** 只用于验证构造期守卫的最小数据源。 */
    private static final class NoopSource implements SnapshotSource<Long, String> {

        @Override
        public String load(Long key) {
            return "";
        }

        @Override
        public void write(java.util.List<SnapshotEntry<Long, String>> entries) {
        }

        @Override
        public Map<String, Object> encode(SnapshotEntry<Long, String> entry) {
            return Map.of("key", entry.key(), "value", entry.value());
        }

        @Override
        public SnapshotEntry<Long, String> decode(Map<String, Object> entry) {
            return new SnapshotEntry<>(((Number) entry.get("key")).longValue(),
                    String.valueOf(entry.get("value")));
        }
    }
}
