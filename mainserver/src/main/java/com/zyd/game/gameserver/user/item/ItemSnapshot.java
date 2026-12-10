package com.zyd.game.gameserver.user.item;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.zyd.game.misc.item.ItemType;

/**
 * <b>一个用户的物品状态（快照模式的 V）</b>：类型 → 定义 id → 数量。
 *
 * <h2>为什么不可变</h2>
 * 快照模式的刷库线程会拿到「某一刻的整份状态」去写库。如果状态是可变的，
 * 刷库写到一半时业务线程改了其中一行，写出去的就是「半新半旧」的一份快照 ——
 * 而且没有任何异常。不可变 + 每次改动换一份新的，让刷库拿到的东西永远不会变。
 *
 * <h2>为什么保留数量为 0 的行</h2>
 * 扣减到 0 时保留一行 {@code 0}，而不是删掉：库里的行与快照的行一一对应，
 * 「没有这一行」与「这一行是 0」就不会在编码/解码、对账与展示时产生两种含义。
 *
 * <h2>拷贝代价</h2>
 * 每次改动复制「该类型的内层 map + 外层 map」。一个用户通常几十行，
 * 单次复制的代价远低于一次数据库往返 —— 这正是用内存换掉热路径往返的地方。
 * 如果实测发现某类物品行数特别大，再换持久化数据结构，不要提前猜。
 *
 * @param byType 类型 → 定义 id → 数量（构造时深拷贝为不可变结构）
 */
public record ItemSnapshot(Map<ItemType, Map<Integer, Long>> byType) {

    public ItemSnapshot {
        Objects.requireNonNull(byType, "byType 不能为 null（空状态请用 ItemSnapshot.empty()）");
        Map<ItemType, Map<Integer, Long>> copy = new EnumMap<>(ItemType.class);
        byType.forEach((type, amounts) -> {
            Objects.requireNonNull(type, "物品类型不能为 null");
            Objects.requireNonNull(amounts, "类型 " + type + " 的数量表不能为 null");
            copy.put(type, Map.copyOf(amounts));
        });
        byType = Map.copyOf(copy);
    }

    /** 空状态。 */
    public static ItemSnapshot empty() {
        return new ItemSnapshot(Map.of());
    }

    /** 某类型某定义的当前数量；没有这一行为 0。 */
    public long amount(ItemType type, int defineId) {
        Map<Integer, Long> amounts = byType.get(type);
        return amounts == null ? 0L : amounts.getOrDefault(defineId, 0L);
    }

    /** 某类型的全部持有（不可变；没有行时为空表）。 */
    public Map<Integer, Long> amounts(ItemType type) {
        return byType.getOrDefault(type, Map.of());
    }

    /** 行数（类型 × 定义；编码/切块用）。 */
    public int rowCount() {
        int rows = 0;
        for (Map<Integer, Long> amounts : byType.values()) {
            rows += amounts.size();
        }
        return rows;
    }

    /** 单行增量（0 增量原样返回）。 */
    public ItemSnapshot withDelta(ItemType type, int defineId, long delta) {
        if (delta == 0) {
            return this;
        }
        Map<Integer, Long> updated = new LinkedHashMap<>(amounts(type));
        updated.put(defineId, Math.addExact(amount(type, defineId), delta));
        return withAmounts(type, updated);
    }

    /** 某类型的一批增量（一次复制，批量用）。 */
    public ItemSnapshot withDeltas(ItemType type, Map<Integer, Long> deltas) {
        if (deltas == null || deltas.isEmpty()) {
            return this;
        }
        Map<Integer, Long> updated = new LinkedHashMap<>(amounts(type));
        deltas.forEach((defineId, delta) -> {
            if (delta != null && delta != 0) {
                updated.put(defineId, Math.addExact(updated.getOrDefault(defineId, 0L), delta));
            }
        });
        return withAmounts(type, updated);
    }

    /**
     * 编码成可落盘的通用形状（关服兜底用）。
     *
     * <p>键是 {@link ItemType#storageName()}，内层键是定义 id 的十进制字符串。
     * 用字符串键是为了让 JSON 往返稳定 —— 数字键在 JSON 里本来也会变成字符串。
     */
    public Map<String, Object> encode() {
        Map<String, Object> encoded = new LinkedHashMap<>();
        byType.forEach((type, amounts) -> {
            Map<String, Object> inner = new LinkedHashMap<>();
            amounts.forEach((defineId, amount) -> inner.put(String.valueOf(defineId), amount));
            encoded.put(type.storageName(), inner);
        });
        return encoded;
    }

    /** 从 {@link #encode()} 的形状还原。 */
    public static ItemSnapshot decode(Map<String, Object> encoded) {
        if (encoded == null || encoded.isEmpty()) {
            return empty();
        }
        Map<ItemType, Map<Integer, Long>> byType = new EnumMap<>(ItemType.class);
        encoded.forEach((typeName, rawAmounts) -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> inner = (Map<String, Object>) rawAmounts;
            Map<Integer, Long> amounts = new LinkedHashMap<>();
            inner.forEach((defineId, amount) -> amounts.put(Integer.parseInt(defineId),
                    ((Number) amount).longValue()));
            byType.put(ItemType.ofStorageName(typeName), amounts);
        });
        return new ItemSnapshot(byType);
    }

    /** 列出全部行（按类型、定义 id 稳定顺序；写库时按它渲染）。 */
    public List<Row> rows() {
        List<Row> rows = new ArrayList<>(rowCount());
        byType.forEach((type, amounts) -> amounts.forEach((defineId, amount) ->
                rows.add(new Row(type, defineId, amount))));
        return rows;
    }

    private ItemSnapshot withAmounts(ItemType type, Map<Integer, Long> updated) {
        Map<ItemType, Map<Integer, Long>> outer = new EnumMap<>(ItemType.class);
        outer.putAll(byType);
        outer.put(type, Map.copyOf(updated));
        return new ItemSnapshot(outer);
    }

    /** 一行持有（写库/日志用）。 */
    public record Row(ItemType type, int defineId, long amount) {
    }
}
