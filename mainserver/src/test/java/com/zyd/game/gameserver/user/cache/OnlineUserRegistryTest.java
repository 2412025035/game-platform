package com.zyd.game.gameserver.user.cache;

import com.zyd.game.gameserver.user.*;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Test;

/**
 * 在线用户表的登记 / 摘除语义：同一 userId 只能在线一次，且<b>摘除必须摘对人</b>。
 *
 * <h2>为什么这两条要单独测</h2>
 * 在线表是「用户是否在线」的唯一判据（{@code isOnline} / {@code getOnlineUserByUserId} 都查它），
 * 而它被两条完全不同的路径改：登录（{@code putIfAbsent}）与会话关闭（按值摘除）。
 * 两处一旦写错，症状都不是报错，而是「明明在线却显示离线」或「离线了还占着在线名额」——
 * 只有在下一次登录、踢人、或统计在线数时才看得出来。
 *
 * <h2>为什么不需要引擎</h2>
 * 本类只依赖 {@link UserImpl}（构造只需 userId）与 {@code ConcurrentHashMap}。
 * {@code UserManager} 是进程单例、类初始化要读引擎配置，所以那段逻辑被抽到了
 * {@link OnlineUserRegistry}；用例只碰这一层。
 *
 * <h2>敏感性验证（1:1）</h2>
 * 把 {@link OnlineUserRegistry#unregister} 的 {@code users.remove(key, value)} 改成
 * {@code users.remove(user.getIdKey()) != null} → {@link #unregisterOnlyRemovesMatchingInstance()}
 * 失败（用一个「同 userId 但不是表里那个」的对象也能把登记摘掉）。
 */
public class OnlineUserRegistryTest {

    @Test
    public void registerRejectsSecondLoginForSameUserId() {
        OnlineUserRegistry registry = new OnlineUserRegistry();
        UserImpl first = new UserImpl(1L);
        UserImpl second = new UserImpl(1L);

        assertTrue("第一次登记必须成功", registry.register(first));
        assertFalse("同一 userId 第二次登记必须失败（调用方按被顶号处理）", registry.register(second));
        assertSame("表里必须还是第一个对象", first, registry.get(1L));
        assertEquals("在线数必须仍是 1", 1, registry.size());
    }

    @Test
    public void unregisterOnlyRemovesMatchingInstance() {
        OnlineUserRegistry registry = new OnlineUserRegistry();
        UserImpl current = new UserImpl(7L);
        UserImpl stale = new UserImpl(7L);
        registry.register(current);

        assertFalse("摘除一个「同 userId 但不是表里那个」的对象必须失败",
                registry.unregister(stale));
        assertTrue("失败时登记必须还在", registry.isOnline(7L));
        assertSame("登记不能被换掉", current, registry.get(7L));

        assertTrue("摘除表里那个对象必须成功", registry.unregister(current));
        assertFalse("摘除后必须不在线", registry.isOnline(7L));
        assertNull("摘除后查不到", registry.get(7L));
    }

    @Test
    public void unregisterUnknownUserReturnsFalse() {
        OnlineUserRegistry registry = new OnlineUserRegistry();
        assertFalse("从未登记过的用户，摘除必须返回 false", registry.unregister(new UserImpl(9L)));
        assertFalse("null 入参必须返回 false 而不是 NPE", registry.unregister(null));
        assertEquals(0, registry.size());
    }

    @Test
    public void snapshotIsACopy() {
        OnlineUserRegistry registry = new OnlineUserRegistry();
        UserImpl user = new UserImpl(3L);
        registry.register(user);

        List<User> snapshot = registry.snapshot();
        assertEquals(1, snapshot.size());

        registry.unregister(user);
        assertEquals("快照是副本，之后的变化不该影响它", 1, snapshot.size());
        assertEquals("表本身必须已经空了", 0, registry.size());
    }
}
