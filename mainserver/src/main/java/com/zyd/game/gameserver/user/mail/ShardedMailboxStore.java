package com.zyd.game.gameserver.user.mail;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.zyd.game.gameserver.db.shard.ShardHandle;
import com.zyd.game.gameserver.db.shard.ShardRouter;
import com.zyd.game.gameserver.db.shard.ShardedStore;
import com.zyd.game.misc.mail.JdbcMailboxStore;
import com.zyd.game.misc.mail.Mail;
import com.zyd.game.misc.mail.MailDraft;
import com.zyd.game.misc.mail.MailboxStore;

/**
 * <b>按收件人分片的邮箱仓储</b>：{@code userId → 目标标识 → 该分片的 {@link JdbcMailboxStore}}。
 *
 * <h2>为什么按 {@code userId} 分片而不是按 {@code MailId}</h2>
 * 邮件的读路径（列表、未读数、领取）都是「某个人看自己的邮箱」，分片键必须是收件人；
 * 按 {@code MailId} 分会让「列我的邮件」变成扫全部库。合服后玩家表 0 迁移，
 * 收件人所在库由 {@code UserDbRouteTable} 决定（老区玩家仍落 {@code user_z<老区号>}）。
 *
 * <h2>为什么拒绝没有 {@code userId} 的旧方法</h2>
 * {@link MailboxStore#find(long)} 与 {@link MailboxStore#withdraw(long, long)} 没有分片键，
 * 唯一能实现的方式是<b>广播扫全部库</b> —— 那既是性能灾难，也会把别的库里的同名 id 当成命中。
 * 所以这里<b>直接抛</b>并指明「必须传 userId」，不提供任何降级实现。
 *
 * <h2>缓存</h2>
 * 目标标识 → {@link JdbcMailboxStore} 缓存一次，交给 {@link ShardedStore}：
 * 适配器本身无状态（每次调用各自借还连接），但「标识 → 数据层」的解析不该在每次读写时
 * 重复走一遍路由。缓存单位是目标（区），不是用户 —— 前提与告警见 {@link ShardedStore}。
 *
 * <h2>一条 SQL 落到哪</h2>
 * {@link ShardedStore} 交给 {@link JdbcMailboxStore} 的执行器带目标标记：
 * DEBUG 日志形如 {@code <shard user_z7.user_mail> update INSERT ...}，
 * 失败时 WARN 同一条目标 + SQL。排障时不需要再猜「这封邮件写进了哪个库」。
 *
 * <p><b>并发</b>：不可变（只持有路由），缓存是并发安全的。
 */
public final class ShardedMailboxStore implements MailboxStore {

    private final ShardedStore<JdbcMailboxStore> stores;

    /**
     * @param router 分片路由（{@code tableName} 应为 {@code user_mail}）
     */
    public ShardedMailboxStore(ShardRouter router) {
        Objects.requireNonNull(router, "router 不能为 null");
        this.stores = new ShardedStore<JdbcMailboxStore>(router,
                (targetId, executor) -> new JdbcMailboxStore(executor));
    }

    @Override
    public void insert(Mail mail) {
        Objects.requireNonNull(mail, "mail 不能为 null");
        shardOf(mail.userId()).store().insert(mail);
    }

    @Override
    public Optional<Long> deliverIfAbsent(String sourceCommandId, MailDraft draft) {
        Objects.requireNonNull(draft, "draft 不能为 null");
        return shardOf(draft.userId()).store().deliverIfAbsent(sourceCommandId, draft);
    }

    @Override
    public List<Mail> listVisible(long userId, long nowMs, int limit) {
        return shardOf(userId).store().listVisible(userId, nowMs, limit);
    }

    @Override
    public int countUnclaimed(long userId, long nowMs) {
        return shardOf(userId).store().countUnclaimed(userId, nowMs);
    }

    @Override
    @Deprecated
    public Optional<Mail> find(long mailId) {
        throw unsupported("find(long mailId)");
    }

    @Override
    public Optional<Mail> find(long userId, long mailId) {
        return shardOf(userId).store().find(userId, mailId);
    }

    @Override
    public boolean markRead(long mailId, long userId, long nowMs) {
        return shardOf(userId).store().markRead(mailId, userId, nowMs);
    }

    @Override
    public boolean claim(long mailId, long userId, long nowMs) {
        return shardOf(userId).store().claim(mailId, userId, nowMs);
    }

    @Override
    public boolean claim(Mail mail, long nowMs) {
        Objects.requireNonNull(mail, "mail");
        return shardOf(mail.userId()).store().claim(mail, nowMs);
    }

    @Override
    @Deprecated
    public boolean withdraw(long mailId, long nowMs) {
        throw unsupported("withdraw(long mailId, long nowMs)");
    }

    @Override
    public boolean withdraw(long userId, long mailId, long nowMs) {
        return shardOf(userId).store().withdraw(userId, mailId, nowMs);
    }

    /**
     * 先拿路由结果再取仓储：调用点能看到 {@link ShardHandle#targetId()}，
     * 而不是一个看不出落在哪个库的 {@link JdbcMailboxStore}。
     */
    private ShardHandle<JdbcMailboxStore> shardOf(long userId) {
        return stores.handleOf(userId);
    }

    private static UnsupportedOperationException unsupported(String method) {
        return new UnsupportedOperationException("<ShardedMailboxStore> 分片模式必须传 userId，禁止广播扫全库："
                + method + "。改用带 userId 的重载（find(userId, mailId) / withdraw(userId, mailId, nowMs)）");
    }

    @Override
    public String toString() {
        return "ShardedMailboxStore[" + stores + "]";
    }
}
