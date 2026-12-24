package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import java.util.Optional;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.gameserver.db.shard.SingleUserShardRouter;
import com.zyd.game.jdbc.Jdbc;

/**
 * {@link JdbcItemCommandRecordStore} 的真实库用例：<b>判重与结果查询</b>。
 *
 * <p>这张表是「同一条命令只产生一次资产结果」的唯一依据 —— 与物品形态无关，
 * 所以没有审计流水的物品（形态 R）也靠它挡重试。
 */
public class JdbcItemCommandRecordStoreTest {

    private static final String FIXTURE_DATABASE = "platform_test_item";

    private static Jdbc jdbc;

    private JdbcItemCommandRecordStore store;

    @BeforeClass
    public static void openDatabase() {
        jdbc = ItemStoreTestDatabase.open(FIXTURE_DATABASE);
    }

    @Before
    public void cleanTable() {
        jdbc.update("DELETE FROM user_item_command");
        store = new JdbcItemCommandRecordStore(jdbc);
    }

    @Test
    public void save后能查到() {
        store.save(record("c1", 1L, "digest-a"));

        ItemCommandRecordStore.Record found = store.find(1L, "c1").orElseThrow();
        assertEquals(1L, found.userId());
        assertEquals("digest-a", found.payloadDigest());
        assertEquals("SUCCESS", found.result());
    }

    @Test
    public void 没记过时查不到() {
        assertTrue(store.find(1L, "never").isEmpty());
    }

    @Test
    public void saveAll一条语句写多条() {
        store.saveAll(List.of(record("c1", 1L, "d1"), record("c2", 2L, "d2")));

        assertEquals(2L, countRows());
        assertTrue(store.find(2L, "c2").isPresent());
    }

    @Test
    public void 重复save时指出并发重复() {
        store.save(record("c1", 1L, "d1"));

        try {
            store.save(record("c1", 1L, "d1"));
            fail("应当报错");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("两次"));
            assertTrue("要说明余额可能已被加过：" + e.getMessage(), e.getMessage().contains("余额"));
        }
    }

    @Test
    public void 同键不同载荷的覆盖不会被静默接受() {
        store.save(record("c1", 1L, "d1"));

        // 表是主键写入（不是 upsert）：第二次写不同载荷必须失败，而不是覆盖掉原记录。
        try {
            store.save(record("c1", 1L, "d2"));
            fail("应当报错");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("两次"));
        }
        assertEquals("原记录不能被覆盖", "d1", store.find(1L, "c1").orElseThrow().payloadDigest());
    }

    @Test
    public void 命令日志落库保留操作员与原因() {
        new CommandJournalSink(new SingleUserShardRouter(jdbc, "item.user_item_command"))
                .write(List.of(new CommandRow("c-log", 1L, "d-log", "SUCCESS", 2L,
                        "admin", "MAIL_CLAIM")));

        ItemCommandRecordStore.Record found = store.find(1L, "c-log").orElseThrow();
        assertEquals("admin", found.operator());
        assertEquals("MAIL_CLAIM", found.reason());
    }

    @Test
    public void commandId为空时拒绝() {
        try {
            store.find(1L, " ");
            fail("应当报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("commandId"));
        }
    }

    // ---------------------------------------------------------------- 测试样例

    private static long countRows() {
        return jdbc.queryLong("SELECT COUNT(*) FROM user_item_command").orElse(0L);
    }

    private static ItemCommandRecordStore.Record record(String commandId, long userId, String digest) {
        return new ItemCommandRecordStore.Record(commandId, userId, digest, "SUCCESS", 1L, "", "");
    }
}
