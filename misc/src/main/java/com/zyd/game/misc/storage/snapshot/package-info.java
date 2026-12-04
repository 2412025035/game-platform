/**
 * <b>SNAPSHOT 模式的机制</b>：缓存即权威，定时把整份状态按绝对值写回库。
 *
 * <h2>为什么把读也放在缓存上</h2>
 * 高频用户数据的读远比写多。如果读要走库，每次扣减前的「够不够」就是一次数据库往返；
 * 缓存权威之后，读与写都只在内存里，玩家路径上没有数据库往返。
 *
 * <h2>正确性的两个前提（由使用方保证）</h2>
 * <ul>
 *   <li><b>同一 key 只有一个写者</b>：写的是绝对值，两个进程同时写同一个 key 时，
 *       后写的会覆盖先写的（包括覆盖掉对方更新的值）。下线 / 跨区 / 接管之前必须
 *       {@code flushOwner} 或 {@code release}；</li>
 *   <li><b>业务上的「先读后改」在 owner 的串行上下文里</b>：{@link SnapshotStore}
 *       只保证单次更新不丢，不保证「读到的够不够」在两次更新之间仍然成立。</li>
 * </ul>
 *
 * <h2>崩溃窗口</h2>
 * 进程崩溃时未刷库的更新会丢（库回退到上一份快照）。需要更强保证的表不要用本模式。
 *
 * @see com.zyd.game.misc.storage.snapshot.SnapshotStore
 * @see com.zyd.game.misc.storage.snapshot.SnapshotSource
 */
package com.zyd.game.misc.storage.snapshot;
