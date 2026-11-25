package com.zyd.game.misc.item;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.zyd.game.jdbc.Jdbc;

/**
 * <b>物品持有的 MySQL 实现</b>：单条 SQL 增减，不做读改写。
 *
 * <h2>为什么不用「先查再 set」</h2>
 * 同一用户被两个线程同时发放时，「查 100 → 加 50 → 写 150」与「查 100 → 加 30 → 写 130」
 * 会互相覆盖，最终比应得少。单条 {@code ON DUPLICATE KEY UPDATE Amount = Amount + ?}
 * 由数据库串行化，不需要应用层加锁。
 *
 * <h2>扣减为什么用条件更新</h2>
 * {@code UPDATE ... WHERE Amount >= ?}：不足时 {@code affectedRows=0}。
 * 这比「先查够不够、再减」少一个竞争窗口 —— 后者在两步之间被别人扣走时，
 * 会把数量减成负数。
 *
 * <h2>不使用显式事务（游戏服约定）</h2>
 * 单条语句天然原子。一次变更的多个物品<b>不是</b>一个事务：
 * 中途库故障会留下半成功状态，调用方据此重试会重复发放。
 * 需要原子性的业务必须设计成单条 SQL（见 `docs/reliable-delivery-design-2026-11-24.md`）。
 *
 * <p><b>表结构</b>：`platform/db/12-platform-item.sql`。
 * <b>并发</b>：{@link Jdbc} 无状态，本类无状态，可跨线程共享。
 */
public final class JdbcItemStore implements ItemStore {

    private static final String SQL_SELECT = "SELECT DefineId, Amount FROM user_item"
            + " WHERE UserId = ? AND ItemType = ?";

    private static final String SQL_ADD = "INSERT INTO user_item(UserId, ItemType, DefineId, Amount, UpdatedAtMs)"
            + " VALUES(?, ?, ?, ?, ?)"
            + " ON DUPLICATE KEY UPDATE Amount = Amount + VALUES(Amount), UpdatedAtMs = VALUES(UpdatedAtMs)";

    private static final String SQL_SUBTRACT = "UPDATE user_item SET Amount = Amount - ?, UpdatedAtMs = ?"
            + " WHERE UserId = ? AND ItemType = ? AND DefineId = ? AND Amount >= ?";

    private final Jdbc jdbc;

    public JdbcItemStore(Jdbc jdbc) {
        if (jdbc == null) {
            throw new IllegalArgumentException("jdbc 不能为 null（连接由组合根给，本模块不建池）");
        }
        this.jdbc = jdbc;
    }

    @Override
    public Map<Integer, Long> read(long userId, ItemType type) {
        List<ItemHolding> rows = jdbc.query(SQL_SELECT,
                rs -> new ItemHolding(rs.getInt("DefineId"), rs.getLong("Amount")),
                userId, type.storageName());
        Map<Integer, Long> result = new LinkedHashMap<>();
        for (ItemHolding row : rows) {
            result.put(row.defineId(), row.amount());
        }
        return result;
    }

    @Override
    public void add(long userId, ItemType type, int defineId, long amount) {
        if (amount <= 0) {
            throw new IllegalArgumentException("增量必须为正（要扣减请调 subtract）：" + amount);
        }
        jdbc.update(SQL_ADD, userId, type.storageName(), defineId, amount, System.currentTimeMillis());
    }

    @Override
    public boolean subtract(long userId, ItemType type, int defineId, long amount) {
        if (amount <= 0) {
            throw new IllegalArgumentException("扣减量必须为正：" + amount);
        }
        int affected = jdbc.update(SQL_SUBTRACT, amount, System.currentTimeMillis(),
                userId, type.storageName(), defineId, amount);
        // affectedRows=0 有两种：行不存在、或 Amount < amount。两者对调用方都是「不够」。
        return affected > 0;
    }
}
