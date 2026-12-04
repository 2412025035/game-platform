/**
 * <b>APPEND_ONLY 模式的机制</b>：只追加的行先入队，定时批量写库；队列满时溢出到本地 outbox。
 *
 * <h2>为什么只追加可以异步</h2>
 * 追加行之间没有「同一行被改两次」的问题：每条都是独立事实。前提是写入幂等
 * （唯一键 + {@code ON DUPLICATE KEY UPDATE}），否则重试与 outbox 回放会重复记账。
 *
 * <h2>三级缓冲</h2>
 * 内存队列 → 本地 outbox（段式文件）→ 显式失败（{@link
 * com.zyd.game.misc.storage.append.JournalOverflowException}）。
 * 前两级不丢数据也不阻塞；到第三级（磁盘也写不进去）时调用方必须决定阻塞还是丢弃。
 *
 * <h2>与快照的顺序</h2>
 * 日志通常必须在快照之后落库（例如命令记录早于余额落库会让重试少发）。
 * 这个顺序不在这里实现，由组合根用 {@code OrderedFlushTarget} 表达。
 *
 * @see com.zyd.game.misc.storage.append.AppendOnlyJournal
 * @see com.zyd.game.misc.storage.append.Outbox
 */
package com.zyd.game.misc.storage.append;
