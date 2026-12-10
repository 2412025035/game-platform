package com.zyd.game.gameserver.user.item;

import java.util.Map;

import com.zyd.game.misc.item.ItemType;

/**
 * <b>物品持有的读写口</b>：按「用户 + 类型 + 定义 id」读与增减。
 *
 * <p><b>为什么它在游戏服而不是公共层</b>：它是<b>用户库存</b>的仓储，写进去就是改玩家资产。
 * 共享的是物品的「描述」（类型、定义、数量），不是「谁能改某个人的库存」。
 * GM、跨服要改库存只能走 RPC 请求游戏服，不能各自持有一个本接口的实现。
 *
 * <h2>原子性边界（2026-12-03 改为快照模式）</h2>
 * 单次更新的「不丢」由缓存层的版本 CAS 保证；但<b>业务上的「先读够不够、再扣」必须在该用户的
 * 串行上下文里</b>（用户 Actor 或离线写锁）。旧实现的数据库条件更新（{@code Amount >= ?}）
 * 已经没有了 —— 扣减的原子性从「数据库保证」变成「同一用户只有一个写者保证」。
 * 这不是性能优化，是正确性前提：两个并发写各自读到旧余额，就会突破上限。
 *
 * <h2>读的语义</h2>
 * 读的是缓存里的最新状态（含尚未落库的变更），不是库里可能落后的那份。
 * 需要「准确答案」的读者（GM 查背包）必须经本进程读，不能直连库。
 *
 * <h2>分片契约（每个实现都必须遵守）</h2>
 * <ul>
 *   <li><b>{@code userId} 是分片键</b>：不同用户可能落在不同的物理库
 *       （生产为 {@code user_z<originZoneId>}）。同一个 {@code userId} 必须永远解析到同一个目标；</li>
 *   <li><b>禁止新增不带 {@code userId} 的方法</b>：那种方法只能广播扫全部库，
 *       既是性能灾难，也会把别的分片里的同名数据当成自己的；</li>
 *   <li><b>跨用户操作必须按分片分别执行</b>，不能假设「一次调用 = 一个库」；</li>
 *   <li><b>排障</b>：DEBUG 日志里的 {@code <shard 目标> ...} 就是这条 SQL 的去向；
 *       代码里要主动问时用 {@code ShardedStore#targetOf(long)} / {@code #handleOf(long)}。</li>
 * </ul>
 *
 * <h2>并发</h2>
 * 实现必须线程安全；但<b>不负责用户级串行</b> —— 调用方先在该用户的串行上下文里执行。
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
     * 批量增加/扣减（同一用户同一类型的多个定义一次改完）。
     *
     * <p>默认实现逐项调 {@link #add} / {@link #subtract}；快照实现覆盖成一次状态替换。
     *
     * @param deltas 定义 id → 增量（可正可负；0 会被跳过）
     */
    default void addAll(long userId, ItemType type, Map<Integer, Long> deltas) {
        deltas.forEach((defineId, delta) -> {
            if (delta == null || delta == 0) {
                return;
            }
            if (delta > 0) {
                add(userId, type, defineId, delta);
            } else {
                subtract(userId, type, defineId, -delta);
            }
        });
    }

    /**
     * 扣减。
     *
     * @return {@code true} = 扣成功；{@code false} = 持有不足
     */
    boolean subtract(long userId, ItemType type, int defineId, long amount);
}
