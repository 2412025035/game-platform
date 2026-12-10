package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.Map;

import org.junit.Test;

import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.writebehind.SpillFormat;

/**
 * {@link ItemSnapshot}：<b>不可变、按类型隔离、编解码可逆（含 JSON 往返后的数字类型）</b>。
 *
 * <p>最后一条是重点：outbox/兜底文件走 JSON，读回来数字是 {@code Double}。
 * 直接强转 {@code Long} 会 {@code ClassCastException}，而那种错误只在「真的回放一次」时出现。
 */
public class ItemSnapshotTest {

    @Test
    public void withDeltaAddsAndKeepsTypesSeparate() {
        ItemSnapshot snapshot = ItemSnapshot.empty()
                .withDelta(ItemType.CURRENCY, 1, 10L)
                .withDelta(ItemType.PROP, 1, 3L)
                .withDelta(ItemType.CURRENCY, 1, 5L);

        assertEquals(15L, snapshot.amount(ItemType.CURRENCY, 1));
        assertEquals(3L, snapshot.amount(ItemType.PROP, 1));
        assertEquals("同 id 不同类型互不影响", 0L, snapshot.amount(ItemType.CURRENCY, 2));
        assertEquals(0L, snapshot.amount(ItemType.PROP, 2));
    }

    @Test
    public void withDeltasAppliesAllInOneCopy() {
        ItemSnapshot snapshot = ItemSnapshot.empty()
                .withDeltas(ItemType.CURRENCY, Map.of(1, 10L, 2, -3L));
        assertEquals(10L, snapshot.amount(ItemType.CURRENCY, 1));
        assertEquals(-3L, snapshot.amount(ItemType.CURRENCY, 2));
    }

    @Test
    public void zeroDeltaReturnsSameInstance() {
        ItemSnapshot snapshot = ItemSnapshot.empty().withDelta(ItemType.CURRENCY, 1, 10L);
        assertSame(snapshot, snapshot.withDelta(ItemType.CURRENCY, 1, 0L));
    }

    @Test
    public void missingRowReadsAsZeroAndEmptyMap() {
        ItemSnapshot snapshot = ItemSnapshot.empty();
        assertEquals(0L, snapshot.amount(ItemType.CURRENCY, 99));
        assertTrue(snapshot.amounts(ItemType.CURRENCY).isEmpty());
        assertEquals(0, snapshot.rowCount());
    }

    @Test
    public void encodeDecodeRoundTripsThroughJson() {
        ItemSnapshot snapshot = ItemSnapshot.empty()
                .withDelta(ItemType.CURRENCY, 1, 10L)
                .withDelta(ItemType.PROP, 2, -5L);

        // 走一次真正的 JSON（与 outbox / 兜底文件同一条路径）。
        Map<String, Object> encoded = SpillFormat.toMap(SpillFormat.toJson(snapshot.encode()));
        ItemSnapshot decoded = ItemSnapshot.decode(encoded);

        assertEquals(10L, decoded.amount(ItemType.CURRENCY, 1));
        assertEquals(-5L, decoded.amount(ItemType.PROP, 2));
        assertEquals(2, decoded.rowCount());
    }

    @Test
    public void rowsListsEveryHolding() {
        ItemSnapshot snapshot = ItemSnapshot.empty()
                .withDelta(ItemType.CURRENCY, 1, 10L)
                .withDelta(ItemType.PROP, 2, 3L);
        assertEquals(2, snapshot.rows().size());
    }
}
