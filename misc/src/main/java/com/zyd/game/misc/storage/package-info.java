/**
 * <b>通用的三种存储写模式</b>：IMMEDIATE（立即写库）、SNAPSHOT（缓存权威 + 定时整行落库）、
 * APPEND_ONLY（只追加 + 批量写库）。
 *
 * <h2>包结构：按模式分层，公共契约在上</h2>
 * <pre>
 * com.zyd.game.misc.storage             公共契约与编排
 *   WriteMode / WriteSemantics / TableWritePolicy / WriteModeGuard
 *   FlushStep / OrderedFlushTarget / DurabilityBarrier
 *   .snapshot                            SNAPSHOT 机制
 *     SnapshotStore / SnapshotSource / SnapshotEntry / SnapshotWriteException
 *   .append                              APPEND_ONLY 机制
 *     AppendOnlyJournal / JournalSink / JournalCodec / Outbox / JournalOverflowException
 * </pre>
 *
 * <p><b>为什么 IMMEDIATE 没有自己的子包</b>：它没有运行时机制 —— 语义就是「每条写一条 SQL」，
 * 通用化的产物只有 {@link TableWritePolicy} 的声明与 {@link WriteModeGuard} 的自检，
 * 两者都在本包。为它建一个空包只会让人以为漏了什么。将来它真的长出机制
 * （例如「单语句 + 有限重试」的执行器）时再单独开包。
 *
 * <h2>三层结构</h2>
 * <ul>
 *   <li>{@link TableWritePolicy} —— <b>声明</b>：哪张表走哪种模式、为什么。
 *       启动期登记，仓储实现用 {@link WriteModeGuard} 自检；</li>
 *   <li>{@code snapshot} / {@code append} 两个子包 —— <b>机制</b>：
 *       缓存与版本、队列与批量、outbox 溢出与回放。它们只认 {@code K/V/T} 与回调，
 *       不认识 JDBC、SQL、表结构；</li>
 *   <li>{@link OrderedFlushTarget} —— <b>编排</b>：一个模块的多个步骤按顺序刷
 *       （例如快照先于日志），关服兜底按步骤号回放。</li>
 * </ul>
 *
 * <p>调度（固定节拍、每模块间隔、失败计数、积压告警、关服排空）仍在
 * {@code com.zyd.game.misc.writebehind}；本包只提供「怎么刷」，不提供「什么时候刷」。
 * 两者通过 {@code FlushTarget} / {@link FlushStep} 对接。
 *
 * <h2>三条不变量（跨模式通用）</h2>
 * <ol>
 *   <li><b>一张表只有一个写者</b>：延迟表的写者就是它的缓存，立即表的写者就是那条 SQL。
 *       业务代码不得绕过所属写者直接改库；</li>
 *   <li><b>快照只写绝对值、日志只追加</b>：绝对值让重试幂等，追加靠唯一键让重放幂等；</li>
 *   <li><b>一个业务步骤不跨模式</b>：跨模式必须先让延迟侧落库（{@link DurabilityBarrier}），
 *       再写立即侧。</li>
 * </ol>
 *
 * <h2>边界</h2>
 * 本包<b>不</b>依赖日志实现、调度器、actor、JDBC；也<b>不</b>提供跨表事务与分布式一致性
 * （单所有者前提由使用方保证）。
 *
 * @see com.zyd.game.misc.storage.snapshot
 * @see com.zyd.game.misc.storage.append
 */
package com.zyd.game.misc.storage;
