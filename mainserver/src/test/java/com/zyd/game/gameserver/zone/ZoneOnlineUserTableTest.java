package com.zyd.game.gameserver.zone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.gameserver.constant.UserPropKey;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.gameserver.user.UserPropBuilder;
import com.zyd.game.gameserver.zone.config.ZoneConfig;
import com.zyd.game.gameserver.zone.config.ZoneResourceConfig;

/**
 * 在线用户表归口到 {@link ZoneResource} 后的口径（纯逻辑，不连库、不起 {@code UserService} 单例）。
 *
 * <h2>为什么值得单独测</h2>
 * 收敛前 {@link Zone} 与 {@link ZoneResource} 各存一份 {@code ConcurrentHashMap} 并双写，
 * 于是有三类缺陷都<b>不会抛异常</b>，只会表现为「在线人数越跑越多 / 变成负数 / 关服关不掉」：
 * <ul>
 *   <li>重复 {@code login}（重连、顶号）无条件 {@code +1}；</li>
 *   <li>重复 {@code logout}（踢人流程与断线回调各调一次）无条件 {@code -1}，把计数压成负数，
 *       而 {@code Zone#isClosed()} 的判据是「计数 &lt;= 0」，负计数会让关服流程误判已清空；</li>
 *   <li>同一人从区 7 切到区 8 重新登录时旧区没 {@code -1}，两个区都把他算作在线。</li>
 * </ul>
 *
 * <h2>为什么不用 {@code Zone#close()} 直接测</h2>
 * {@code close()} 内部走 {@code UserService.instance}，它是进程单例、构造时读 {@code ServerEngine}
 * 配置，用例里拿不到引擎。所以只验证它的选择口径 {@link Zone#onlineUserIdsToKickOnClose()}。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link ZoneResource#login(int, User)} 里「同区重复登录不动计数」的判断删掉、改成每次无条件
 * {@code incrementAndGet()} → {@link #repeatedLoginDoesNotDoubleCount()} 与
 * {@link #concurrentLoginLogoutKeepsCountsConsistent()} 变红；改回即绿。
 */
public class ZoneOnlineUserTableTest {

    private static final int UNIT_ID = 70;
    private static final int ZONE_7 = 7;
    private static final int ZONE_8 = 8;

    private ZoneResource unit;
    private Zone zone7;
    private Zone zone8;

    @Before
    public void setUp() {
        ZoneResourceConfig resourceConfig = new ZoneResourceConfig(UNIT_ID, "zone_db_70", "cache_redis1", null);
        unit = new ZoneResource(resourceConfig, zoneIds -> Collections.<Zone>emptyList());
        zone7 = new Zone(zoneConfig(ZONE_7), unit);
        zone8 = new Zone(zoneConfig(ZONE_8), unit);
    }

    @Test
    public void loginAndLogoutAreVisibleFromBothSidesWithExactCounts() {
        User user = new FakeUser(70000001L);

        zone7.login(user);

        assertSame("区级查询能查到", user, zone7.getOnlineUser(70000001L));
        assertSame("单元级查询能查到", user, unit.getOnlineUser(70000001L));
        assertEquals("本区计数 +1", 1, zone7.getOnlineUserCount());
        assertEquals("兄弟区计数不受影响", 0, zone8.getOnlineUserCount());
        assertEquals("单元总表 1 条", 1, unit.getOnlineUsers().size());
        assertFalse("本区在线人数未到上限", zone7.isUserFull());

        zone7.logout(user);

        assertNull("登出后区级查不到", zone7.getOnlineUser(70000001L));
        assertNull("登出后单元级也查不到", unit.getOnlineUser(70000001L));
        assertEquals(0, zone7.getOnlineUserCount());
        assertTrue("全部登出后本区视为已关完", zone7.isClosed());
    }

    @Test
    public void repeatedLoginDoesNotDoubleCount() {
        User user = new FakeUser(70000002L);

        zone7.login(user);
        zone7.login(user);
        zone7.login(user);

        assertEquals("同区重复登录只算一个人", 1, zone7.getOnlineUserCount());
        assertEquals("在线表也只有一条", 1, unit.getOnlineUsers().size());
        assertSame(user, zone7.getOnlineUser(70000002L));
    }

    @Test
    public void repeatedLogoutNeverGoesNegative() {
        User user = new FakeUser(70000003L);

        zone7.login(user);
        zone7.logout(user);
        zone7.logout(user);
        zone7.logout(user);

        assertEquals("重复 logout 不能减成负数", 0, zone7.getOnlineUserCount());
        assertEquals("单元级计数也不能为负", 0, unit.getOnlineUserCount(ZONE_7));
        assertTrue(zone7.isClosed());
    }

    @Test
    public void switchingLoginZoneMovesTheCountAndTheEntry() {
        User user = new FakeUser(70000004L);

        zone7.login(user);
        zone8.login(user);

        assertEquals("旧区 -1", 0, zone7.getOnlineUserCount());
        assertEquals("新区 +1", 1, zone8.getOnlineUserCount());
        assertEquals("单元总数不变（还是同一个人）", 1, unit.getOnlineUsers().size());
        assertNull("旧区看不到这个人了", zone7.getOnlineUser(70000004L));
        assertSame("新区能看到", user, zone8.getOnlineUser(70000004L));
    }

    @Test
    public void closeOnlyKicksUsersOfThisZone() {
        User user7 = new FakeUser(70000005L);
        User user8 = new FakeUser(80000006L);
        zone7.login(user7);
        zone8.login(user8);

        assertEquals("区 7 只踢从区 7 登录的人", Collections.singletonList(70000005L),
                zone7.onlineUserIdsToKickOnClose());
        assertEquals("区 8 只踢从区 8 登录的人", Collections.singletonList(80000006L),
                zone8.onlineUserIdsToKickOnClose());

        zone7.logout(user7);

        assertTrue("本区清空后 isClosed 变真", zone7.isClosed());
        assertFalse("兄弟区仍有人在线，不能被误判为已关完", zone8.isClosed());
    }

    @Test
    public void concurrentLoginLogoutKeepsCountsConsistent() throws Exception {
        final int threadCount = 8;
        final int iterationsPerThread = 2000;
        final User[] users = new User[50];
        for (int i = 0; i < users.length; i++) {
            users[i] = new FakeUser(70000000L + i);
        }

        CountDownLatch startGate = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>(threadCount);
        for (int t = 0; t < threadCount; t++) {
            final int threadIndex = t;
            Thread thread = new Thread(() -> {
                try {
                    startGate.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int i = 0; i < iterationsPerThread; i++) {
                    int pick = (i + threadIndex) % users.length;
                    Zone zone = ((i + threadIndex) & 1) == 0 ? zone7 : zone8;
                    zone.login(users[pick]);
                    if ((i + threadIndex) % 3 == 0) {
                        zone.logout(users[pick]);
                    }
                }
            }, "online-table-" + t);
            threads.add(thread);
            thread.start();
        }
        startGate.countDown();
        for (Thread thread : threads) {
            thread.join(30_000L);
            assertFalse("压测线程必须在超时内结束", thread.isAlive());
        }

        int count7 = unit.getOnlineUserCount(ZONE_7);
        int count8 = unit.getOnlineUserCount(ZONE_8);
        assertTrue("区 7 计数不能为负", count7 >= 0);
        assertTrue("区 8 计数不能为负", count8 >= 0);
        assertEquals("区 7 计数必须等于该区真实条目数", unit.getOnlineUsersOfZone(ZONE_7).size(), count7);
        assertEquals("区 8 计数必须等于该区真实条目数", unit.getOnlineUsersOfZone(ZONE_8).size(), count8);
        assertEquals("两个区的计数之和必须等于在线表大小", unit.getOnlineUsers().size(), count7 + count8);
    }

    private static ZoneConfig zoneConfig(int zoneId) {
        long now = System.currentTimeMillis();
        long farPast = now - 365L * 24 * 60 * 60 * 1000;
        long farFuture = now + 365L * 24 * 60 * 60 * 1000;
        return new ZoneConfig(zoneId, "s" + zoneId, zoneId, UNIT_ID, new Date(farPast), true, false, 0, 1000, 5000,
                new Date(farPast), new Date(farFuture), new Date(farPast), new Date(farFuture),
                "", "", new Date(now),
                new LinkedHashSet<String>(), 0);
    }

    /** 最小 User 实现：只实现身份方法，其余抛 {@link UnsupportedOperationException}。 */
    private static final class FakeUser implements User {

        private final long userId;

        private FakeUser(long userId) {
            this.userId = userId;
        }

        @Override
        public Integer getSessionIdKey() {
            return (int) userId;
        }

        @Override
        public long getRegisterTimeNS() {
            return 1000L;
        }

        @Override
        public String getIP() {
            return "127.0.0.1";
        }

        @Override
        public Long getIdKey() {
            return userId;
        }

        @Override
        public long getId() {
            return userId;
        }

        @Override
        public Zone getZone() {
            throw new UnsupportedOperationException("本用例不使用");
        }

        @Override
        public <T> T getUserPropDirectly(UserPropKey propKey) {
            throw new UnsupportedOperationException("本用例不使用");
        }

        @Override
        public <T> T getUserPropMaybeNull(UserPropKey propKey) {
            throw new UnsupportedOperationException("本用例不使用");
        }

        @Override
        public <T> T putUserProp(UserPropKey propKey, T propValue) {
            throw new UnsupportedOperationException("本用例不使用");
        }

        @Override
        public <T> T deleteUserProp(UserPropKey propKey) {
            throw new UnsupportedOperationException("本用例不使用");
        }

        @Override
        public <T> T getUserPropNotNull(UserPropKey propKey, UserPropBuilder<T> builder) {
            throw new UnsupportedOperationException("本用例不使用");
        }
    }
}
