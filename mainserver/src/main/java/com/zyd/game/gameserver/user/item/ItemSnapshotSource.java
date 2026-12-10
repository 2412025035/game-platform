package com.zyd.game.gameserver.user.item;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.zyd.game.gameserver.db.shard.ShardHandle;
import com.zyd.game.gameserver.db.shard.ShardRouter;
import com.zyd.game.gameserver.db.shard.ShardedStore;
import com.zyd.game.jdbc.DeferredSql;
import com.zyd.game.jdbc.SqlExecutor;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.storage.snapshot.SnapshotEntry;
import com.zyd.game.misc.storage.snapshot.SnapshotSource;
import com.zyd.game.misc.storage.snapshot.SnapshotWriteException;

/**
 * <b>{@code user_item} 的快照数据源</b>：一次读一个用户的全部行，写回时整行绝对值覆盖。
 *
 * <h2>为什么加载要一次读完所有类型</h2>
 * 快照是「这个用户的完整状态」。只读某一种类型会让整份写回把没读到的类型当成 0 ——
 * 那是静默清零玩家资产。所以加载是一条 {@code WHERE UserId = ?}（不带类型条件）。
 *
 * <h2>为什么写是绝对值而不是加增量</h2>
 * 缓存里已经是最终值，写回就是「把当前状态登记到库」。绝对值让重试幂等：
 * 写失败重试写的是最新状态，不会像增量那样重复累加。
 *
 * <h2>切块单位是「用户」，不是「行」</h2>
 * 一条多行语句是原子的；但一个用户的整份状态如果被切到两条语句里，
 * 第二条失败时「这个用户写了一半」，而失败报告按 key 走 —— 无法表达「一半」。
 * 所以切块时先按用户整块放，放不下就另起一条语句（单个用户超过上限时独占一条）。
 *
 * <p><b>并发</b>：无状态；{@link SqlExecutor} 由路由给出，本类不建池。
 */
public final class ItemSnapshotSource implements SnapshotSource<Long, ItemSnapshot> {

    private static final String SQL_LOAD =
            "SELECT ItemType, DefineId, Amount FROM user_item WHERE UserId = ?";

    private static final String SQL_UPSERT_HEAD =
            "INSERT INTO user_item(UserId, ItemType, DefineId, Amount, UpdatedAtMs) VALUES ";

    private static final String SQL_UPSERT_ROW = "(?, ?, ?, ?, ?)";

    private static final String SQL_UPSERT_TAIL =
            " ON DUPLICATE KEY UPDATE Amount = VALUES(Amount), UpdatedAtMs = VALUES(UpdatedAtMs)";

    /**
     * 一条语句最多写多少行（= 2500 个占位符）。
     *
     * <p>两个硬上限：MySQL 的 {@code max_allowed_packet}（默认 4MB）与占位符数量。
     * 500 行 × 5 参数 ≈ 60KB，离 4MB 很远；参数数也远低于任何驱动的上限。
     */
    static final int BATCH_ROWS = 500;

    /**
     * 目标 → 数据层。执行器带目标标记：DEBUG 日志形如
     * {@code <shard user_z7.user_item> query SELECT ...}，失败时 WARN 同一条目标 + SQL。
     */
    private final ShardedStore<SqlExecutor> shards;

    public ItemSnapshotSource(ShardRouter router) {
        if (router == null) {
            throw new IllegalArgumentException("router 不能为 null（连接由组合根给，本模块不建池）");
        }
        this.shards = new ShardedStore<SqlExecutor>(router, (targetId, executor) -> executor);
    }

    @Override
    public ItemSnapshot load(Long userId) {
        ShardHandle<SqlExecutor> shard = shards.handleOf(userId);
        List<ItemSnapshot.Row> rows = shard.store().query(SQL_LOAD,
                rs -> new ItemSnapshot.Row(ItemType.ofStorageName(rs.getString("ItemType")),
                        rs.getInt("DefineId"), rs.getLong("Amount")),
                userId);
        if (rows.isEmpty()) {
            return ItemSnapshot.empty();
        }
        Map<ItemType, Map<Integer, Long>> byType = new LinkedHashMap<>();
        for (ItemSnapshot.Row row : rows) {
            byType.computeIfAbsent(row.type(), ignored -> new LinkedHashMap<>())
                    .put(row.defineId(), row.amount());
        }
        return new ItemSnapshot(byType);
    }

    @Override
    public void write(List<SnapshotEntry<Long, ItemSnapshot>> entries) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        Map<String, List<SnapshotEntry<Long, ItemSnapshot>>> byTarget = new LinkedHashMap<>();
        for (SnapshotEntry<Long, ItemSnapshot> entry : entries) {
            byTarget.computeIfAbsent(shards.targetOf(entry.key()), ignored -> new ArrayList<>())
                    .add(entry);
        }
        Set<Long> completed = new LinkedHashSet<>();
        long now = System.currentTimeMillis();
        for (Map.Entry<String, List<SnapshotEntry<Long, ItemSnapshot>>> target : byTarget.entrySet()) {
            SqlExecutor database = shards.forTarget(target.getKey());
            List<SnapshotEntry<Long, ItemSnapshot>> users = target.getValue();
            int index = 0;
            while (index < users.size()) {
                List<Object[]> rows = new ArrayList<>();
                List<Long> chunkUsers = new ArrayList<>();
                while (index < users.size()) {
                    SnapshotEntry<Long, ItemSnapshot> user = users.get(index);
                    int userRows = user.value().rowCount();
                    if (!rows.isEmpty() && rows.size() + userRows > BATCH_ROWS) {
                        break;
                    }
                    index++;
                    if (userRows == 0) {
                        // 空状态没有行要写：直接算完成，不要为它发一条空语句。
                        chunkUsers.add(user.key());
                        continue;
                    }
                    for (ItemSnapshot.Row row : user.value().rows()) {
                        rows.add(new Object[] {user.key(), row.type().storageName(), row.defineId(),
                                row.amount(), now});
                    }
                    chunkUsers.add(user.key());
                }
                if (!rows.isEmpty()) {
                    DeferredSql.Rendered rendered = DeferredSql.render(SQL_UPSERT_HEAD,
                            SQL_UPSERT_ROW, SQL_UPSERT_TAIL, rows);
                    try {
                        database.update(rendered.sql(), rendered.args());
                    } catch (RuntimeException e) {
                        throw new SnapshotWriteException("目标「" + target.getKey() + "」写 "
                                + chunkUsers.size() + " 个用户失败（已完成 " + completed.size()
                                + " 个用户）", completed, e);
                    }
                }
                completed.addAll(chunkUsers);
            }
        }
    }

    @Override
    public Map<String, Object> encode(SnapshotEntry<Long, ItemSnapshot> entry) {
        return Map.of("userId", entry.key(), "state", entry.value().encode());
    }

    @Override
    @SuppressWarnings("unchecked")
    public SnapshotEntry<Long, ItemSnapshot> decode(Map<String, Object> entry) {
        return new SnapshotEntry<>(((Number) entry.get("userId")).longValue(),
                ItemSnapshot.decode((Map<String, Object>) entry.get("state")));
    }
}
