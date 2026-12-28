package com.zyd.game.gameserver.user.cache;

import com.zyd.game.gameserver.user.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 在线用户登记表：谁在线、这条会话是不是该用户<b>当前</b>那条会话。
 *
 * <p><b>为什么单独一个类</b>：{@link UserManager} 是进程单例，它的类初始化会去读配置
 * （{@code OfflineUserCacheSize} / {@code OfflineUserCacheExpiredTimeMS}），
 * 用例一引用它就把整条配置链拉起来（未初始化时直接 NPE）。在线表这段逻辑零外部依赖，
 * 抽出来后用例才能直接断言「同一 userId 不能重复在线」「摘除必须摘对人」。
 *
 * <p><b>为什么摘除是「按值」而不是「按键」</b>：{@code logout(user)} 的入参来自
 * 「即将关闭的那条会话」持有的 {@code User} 属性。如果这条关闭是<b>迟到</b>的
 * （用户已经重新登录、在线表里换成了同一个 {@code UserImpl} 实例或新实例），
 * 按键摘除会把<b>新会话</b>的登记抹掉 —— 用户还在线，但 {@code isOnline} 变成 false，
 * 之后所有「是否在线」的判断都错，而日志里只有一条正常的 logout。
 * 按值摘除（{@code remove(key, value)}）保证只有「表里这条登记确实属于这次关闭的用户对象」时才摘。
 *
 * <p><b>并发</b>：底层是 {@link ConcurrentHashMap}，各方法本身线程安全；
 * 「登记 → 更新会话身份」这两步不是原子的，见
 * {@code mainserver/docs/lifecycle-and-concurrency.md} 的竞态分析（当前单传输下不可达，
 * 多传输/多连接接入前必须把身份绑定挪到登记之前）。
 *
 * <p>包内可见：调用方只有 {@link UserManager} 与它的用例。
 */
public final class OnlineUserRegistry {

    private final ConcurrentHashMap<Long, UserImpl> users = new ConcurrentHashMap<Long, UserImpl>();

    /**
     * 登记一条在线用户。
     *
     * @return {@code true} 表示登记成功；{@code false} 表示该 userId 已在线（调用方按「被顶号」处理）
     */
    public boolean register(UserImpl user) {
        return users.putIfAbsent(user.getIdKey(), user) == null;
    }

    public UserImpl get(Long userId) {
        return users.get(userId);
    }

    public boolean isOnline(Long userId) {
        return users.containsKey(userId);
    }

    public int size() {
        return users.size();
    }

    /** 快照：调用方遍历期间表可能变化，所以给副本。 */
    public List<User> snapshot() {
        return new ArrayList<User>(users.values());
    }

    /**
     * 摘除在线登记，<b>只有表里存的确实是这个对象时</b>才摘。
     *
     * @return {@code true} 表示本次调用真的摘掉了；{@code false} 表示表里没有它或已换成别的对象
     *         （迟到的旧会话关闭、重复关闭都走这条分支，调用方应跳过后续的离线化处理）
     */
    public boolean unregister(UserImpl user) {
        return user != null && users.remove(user.getIdKey(), user);
    }
}
