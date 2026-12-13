package com.zyd.game.misc.mail.broadcast;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** 玩家分片上的全服邮件状态；所有方法必须带 userId 作为分片键。 */
public interface BroadcastStateStore {

    List<BroadcastState> findAll(long userId, Collection<Long> broadcastIds);

    Optional<BroadcastState> find(long userId, long broadcastId);

    /** 首次已读；重复调用保留第一次时间。 */
    boolean markRead(long userId, long broadcastId, long nowMs);

    /** 条件更新未领取状态；claimCommandId 首次写入后不变。 */
    boolean claim(long userId, long broadcastId, long nowMs, String claimCommandId);
}
