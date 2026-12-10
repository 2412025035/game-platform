package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.gameserver.db.shard.SingleUserShardRouter;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.storage.snapshot.SnapshotEntry;

/**
 * {@link ItemSnapshotSource} 的 SQL 形状：<b>读是整份状态、写是绝对值且幂等、类型互不影响</b>。
 *
 * <h2>为什么必须用真实库</h2>
 * 这三个缺陷都不会编译失败，只会让数据「看起来对、实际不对」：
 * <ul>
 *   <li>把绝对值写成累加（{@code Amount = Amount + VALUES(Amount)}）→ 重试一次余额翻倍；</li>
 *   <li>主键里漏了 {@code ItemType} → 同 id 的货币与道具互相覆盖；</li>
 *   <li>加载只读一种类型 → 整份写回把另一种类型清零。</li>
 * </ul>
 *
 * <p><b>缺省跳过</b>：本模块不声明 JDBC 驱动，用
 * {@code -Dplatform.db.properties=<仓库外文件> -Preal-db-tests} 显式开启。
 */
public class ItemSnapshotSourceTest {

    private static final String FIXTURE_DATABASE = "platform_test_item";

    private static final long USER = 1L;

    private static Jdbc jdbc;

    private ItemSnapshotSource source;

    @BeforeClass
    public static void openDatabase() {
        jdbc = ItemStoreTestDatabase.open(FIXTURE_DATABASE);
    }

    @Before
    public void setUp() {
        jdbc.update("DELETE FROM user_item");
        source = new ItemSnapshotSource(new SingleUserShardRouter(jdbc, "item.user_item"));
    }

    @Test
    public void loadReadsAllTypesAndRows() {
        insert(USER, ItemType.CURRENCY, 1, 100L);
        insert(USER, ItemType.PROP, 1, 7L);

        ItemSnapshot snapshot = source.load(USER);
        assertEquals(100L, snapshot.amount(ItemType.CURRENCY, 1));
        assertEquals(7L, snapshot.amount(ItemType.PROP, 1));
        assertEquals("没有行时是空状态，不是 null", ItemSnapshot.empty(), source.load(2L));
    }

    @Test
    public void writeIsAbsoluteAndIdempotent() {
        source.write(List.of(entry(USER, ItemType.CURRENCY, 1, 100L)));
        assertEquals(100L, amountOf(USER));

        source.write(List.of(entry(USER, ItemType.CURRENCY, 1, 150L)));
        assertEquals("写绝对值：第二次必须是 150，不是 250", 150L, amountOf(USER));

        source.write(List.of(entry(USER, ItemType.CURRENCY, 1, 150L)));
        assertEquals("同一份快照写两次结果不变（重试安全）", 150L, amountOf(USER));
    }

    @Test
    public void writeKeepsTypesSeparate() {
        source.write(List.of(new SnapshotEntry<>(USER, ItemSnapshot.empty()
                .withDelta(ItemType.CURRENCY, 1, 10L)
                .withDelta(ItemType.PROP, 1, 3L))));

        assertEquals(10L, amountOf(USER, ItemType.CURRENCY, 1));
        assertEquals(3L, amountOf(USER, ItemType.PROP, 1));
    }

    @Test
    public void writeAllowsNegativeAmounts() {
        // 欠款语义：负数必须原样写入，不能被夹成 0。
        source.write(List.of(entry(USER, ItemType.CURRENCY, 1, -30L)));
        assertEquals(-30L, amountOf(USER));
    }

    @Test
    public void writeEmptyStateWritesNothingButReportsSuccess() {
        source.write(List.of(new SnapshotEntry<>(USER, ItemSnapshot.empty())));
        assertEquals("空状态没有行要写", 0, countOf(USER));
    }

    @Test
    public void encodeDecodeRoundTrips() {
        SnapshotEntry<Long, ItemSnapshot> entry = new SnapshotEntry<>(USER, ItemSnapshot.empty()
                .withDelta(ItemType.CURRENCY, 1, 10L)
                .withDelta(ItemType.PROP, 2, -5L));
        SnapshotEntry<Long, ItemSnapshot> decoded = source.decode(source.encode(entry));
        assertEquals(entry.key(), decoded.key());
        assertEquals(10L, decoded.value().amount(ItemType.CURRENCY, 1));
        assertEquals(-5L, decoded.value().amount(ItemType.PROP, 2));
        assertTrue(decoded.value().rowCount() == 2);
    }

    private static SnapshotEntry<Long, ItemSnapshot> entry(long userId, ItemType type, int defineId,
                                                           long amount) {
        return new SnapshotEntry<>(userId, ItemSnapshot.empty().withDelta(type, defineId, amount));
    }

    private static void insert(long userId, ItemType type, int defineId, long amount) {
        jdbc.update("INSERT INTO user_item(UserId, ItemType, DefineId, Amount, UpdatedAtMs)"
                + " VALUES(?, ?, ?, ?, 0)", userId, type.storageName(), defineId, amount);
    }

    private static long amountOf(long userId) {
        return amountOf(userId, ItemType.CURRENCY, 1);
    }

    private static long amountOf(long userId, ItemType type, int defineId) {
        List<Long> amounts = jdbc.query(
                "SELECT Amount FROM user_item WHERE UserId = ? AND ItemType = ? AND DefineId = ?",
                rs -> rs.getLong("Amount"), userId, type.storageName(), defineId);
        return amounts.isEmpty() ? 0L : amounts.get(0);
    }

    private static int countOf(long userId) {
        return jdbc.query("SELECT UserId FROM user_item WHERE UserId = ?",
                rs -> rs.getInt("UserId"), userId).size();
    }
}
