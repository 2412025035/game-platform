package com.zyd.game.gameserver.counter;

import java.util.List;
import java.util.Map;

/**
 * <b>计数器端口</b>：按 {@code (业务主键, key)} 存一个 {@code long}，可选过期。
 *
 * <h2>与对象存储的区别（别混用）</h2>
 * 计数器存的是<b>一个数字</b>，语义是「可以原子自增」；对象存储存的是一整块对象、覆盖写。
 * 用对象存储做计数会丢更新（读-改-写不是原子的），用计数器存对象是不可能的。
 *
 * <h2>过期语义（与对象存储一致）</h2>
 * 过期行读出来是 {@code 0}，行本身留在表里 —— 需要回收空间另做清理。
 * 自增时若发现已过期，<b>从 0 重新开始</b>（见 {@link DbCounter} 的 SQL），
 * 这样「每日计数」不需要额外的清零任务。
 *
 * <h2>失败语义</h2>
 * 读写失败抛异常。返回 {@code 0} 只表示「没有这个 key / 已过期」，不表示「库挂了」。
 *
 * <p><b>并发</b>：实现必须可跨线程共享；自增的原子性由实现保证（单条 SQL，不是读-改-写）。
 */
public interface Counter {

    /** 计数器名（日志与排查用）。 */
    String getName();

    /** 读一个计数；没有该 key 或已过期时返回 {@code 0}。 */
    long getLong(long id, String key);

    /** 读一个计数，截断成 {@code int}（调用方确认过取值范围时用）。 */
    int getInt(long id, String key);

    /**
     * 自增（可为负）并返回自增后的值。
     *
     * <p><b>注意</b>：自增本身是原子的（单条 upsert），但「自增后读回」是两条语句，
     * 并发下读到的可能已被别人加过。要「严格拿到我这次的结果」需要别的机制
     * （例如数据库自增主键、或带版本号的条件更新）—— 现有调用方都不需要。
     */
    long incr(long id, String key, long increment);

    /** 直接写一个值（覆盖），不带过期。 */
    void set(long id, String key, long value);

    /** 直接写一个值，并在 {@code timestamp}（epoch 毫秒）之后视为 0。 */
    void setAndExpireAtTimestamp(long id, String key, long value, long timestamp);

    /** 自增，并把过期时间设为 {@code timestamp}（epoch 毫秒）。 */
    void incrAndExpireAtTimestamp(long id, String key, long increment, long timestamp);

    /** 批量读；不存在的 key 不出现在返回的 Map 里。 */
    Map<String, Long> getMap(long id, List<String> keys);

    /** 删掉一个计数；返回「是否确实删掉了行」。 */
    boolean delete(long id, String key);
}
