package com.zyd.game.misc.item;

import java.util.Map;

/**
 * <b>物品持有的读写口</b>：按「用户 + 类型 + 定义 id」读与增减。
 *
 * <h2>为什么增减是两条语义不同的方法</h2>
 * 增加用 upsert（行不存在就建），扣减用条件更新（{@code Amount >= ?}）。
 * 把两者合成一个 {@code setAmount} 会让调用方先读再写 —— 那是<b>读改写竞争</b>：
 * 同一用户被两个线程同时发放时，后写的覆盖先写的。单条 SQL 由数据库保证原子。
 *
 * <h2>原子性边界</h2>
 * <b>单个 {@link Item} 的增减是原子的</b>；一次变更里的多个物品<b>不是</b> ——
 * 中途库故障会留下「前几个写上了、后面没写」。需要原子时不要在这里加事务
 * （游戏服约定），而是把该业务设计成单条 SQL。
 *
 * <h2>并发</h2>
 * 实现必须线程安全，但<b>不负责用户级串行</b>：调用方要先在「该用户的串行上下文」
 * （Actor / 会话 lane）里执行，否则两个并发变更的校验会基于过期快照。
 */
public interface ItemStore {

    /**
     * 读该用户某类型的全部持有。
     *
     * @return 定义 id → 持有量；没有行时为空表（不是 null）
     */
    Map<Integer, Long> read(long userId, ItemType type);

    /**
     * 增加（行不存在则插入）。
     *
     * <p><b>不返回新值</b>：调用方的校验基于「读取时的快照」，而增量是原子的；
     * 返回新值需要再读一次，那个值在并发下也未必是「本次之后」的值。需要新值就重新读。
     */
    void add(long userId, ItemType type, int defineId, long amount);

    /**
     * 扣减（条件更新：当前持有必须足够）。
     *
     * @return {@code true} = 扣成功；{@code false} = 持有不足或行不存在
     */
    boolean subtract(long userId, ItemType type, int defineId, long amount);
}
