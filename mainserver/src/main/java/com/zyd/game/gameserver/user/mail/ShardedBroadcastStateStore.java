package com.zyd.game.gameserver.user.mail;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.zyd.game.gameserver.db.shard.ShardRouter;
import com.zyd.game.gameserver.db.shard.ShardedStore;
import com.zyd.game.misc.mail.broadcast.BroadcastState;
import com.zyd.game.misc.mail.broadcast.BroadcastStateStore;
import com.zyd.game.misc.mail.broadcast.JdbcBroadcastStateStore;

/** 全服邮件玩家状态按 userId 路由；不允许无 userId 的广播操作。 */
public final class ShardedBroadcastStateStore implements BroadcastStateStore {

    private final ShardedStore<JdbcBroadcastStateStore> stores;

    public ShardedBroadcastStateStore(ShardRouter router) {
        this.stores = new ShardedStore<>(router,
                (target, executor) -> new JdbcBroadcastStateStore(executor));
    }

    @Override
    public List<BroadcastState> findAll(long userId, Collection<Long> broadcastIds) {
        return store(userId).findAll(userId, broadcastIds);
    }

    @Override
    public Optional<BroadcastState> find(long userId, long broadcastId) {
        return store(userId).find(userId, broadcastId);
    }

    @Override
    public boolean markRead(long userId, long broadcastId, long nowMs) {
        return store(userId).markRead(userId, broadcastId, nowMs);
    }

    @Override
    public boolean claim(long userId, long broadcastId, long nowMs, String claimCommandId) {
        return store(userId).claim(userId, broadcastId, nowMs, claimCommandId);
    }

    private JdbcBroadcastStateStore store(long userId) {
        return stores.handleOf(userId).store();
    }
}
