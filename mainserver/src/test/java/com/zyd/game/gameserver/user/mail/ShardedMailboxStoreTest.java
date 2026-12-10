package com.zyd.game.gameserver.user.mail;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.gameserver.db.shard.RecordingShardExecutor;
import com.zyd.game.gameserver.db.shard.ZoneUserShardRouter;
import com.zyd.game.gameserver.zone.config.UserDbRouteTable;
import com.zyd.game.gameserver.zone.config.ZoneUserIdCodec;
import com.zyd.game.misc.mail.Mail;
import com.zyd.game.misc.mail.MailType;

/**
 * {@link ShardedMailboxStore} 的分片路由（纯逻辑：两个记账执行器冒充两个库）。
 *
 * <h2>为什么值得单独测</h2>
 * 邮件按<b>收件人</b>分片。错了的表现是「玩家看不到自己的邮件」或「看到别人的」，
 * 而两种都不会抛异常。另外旧的无 {@code userId} 方法<b>必须直接拒绝</b> ——
 * 若给了「广播扫全库」的降级实现，一次查询就会变成全服操作。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code storeOf(userId)} 改成固定返回 {@code user_z7} 的实例 →
 * {@link #everyOperationLandsInTheOwnersShard()} 红（8 服的操作落进了 7 服的库）。
 */
public class ShardedMailboxStoreTest {

    private static final long USER_ZONE7 = ZoneUserIdCodec.encode(7, 1);
    private static final long USER_ZONE8 = ZoneUserIdCodec.encode(8, 1);
    private static final long NOW = 1_700_000_000_000L;

    private RecordingShardExecutor zone7;
    private RecordingShardExecutor zone8;
    private ShardedMailboxStore store;

    @Before
    public void setUp() {
        zone7 = new RecordingShardExecutor("user_z7");
        zone8 = new RecordingShardExecutor("user_z8");
        Map<String, RecordingShardExecutor> executors = new LinkedHashMap<String, RecordingShardExecutor>();
        executors.put("user_z7", zone7);
        executors.put("user_z8", zone8);
        UserDbRouteTable table = routeTable();
        store = new ShardedMailboxStore(new ZoneUserShardRouter(() -> table, executors::get, "user_mail"));
    }

    @Test
    public void everyOperationLandsInTheOwnersShard() {
        Mail mail7 = mail(1001L, USER_ZONE7);
        Mail mail8 = mail(2001L, USER_ZONE8);

        store.insert(mail7);
        store.insert(mail8);
        store.listVisible(USER_ZONE7, NOW, 10);
        store.countUnclaimed(USER_ZONE8, NOW);
        store.markRead(1001L, USER_ZONE7, NOW);
        store.claim(2001L, USER_ZONE8, NOW);
        store.withdraw(USER_ZONE7, 1001L, NOW);

        assertEquals("7 服：insert + markRead + withdraw 三次写", 3, zone7.updates().size());
        assertEquals("8 服：insert + claim 两次写", 2, zone8.updates().size());
        assertEquals("7 服：listVisible 一次查询", 1, zone7.queries().size());
        assertEquals("8 服：countUnclaimed 一次查询", 1, zone8.queries().size());
    }

    @Test
    public void findWithUserIdIsRoutedToTheOwnersShard() {
        assertFalse(store.find(USER_ZONE7, 1001L).isPresent());

        assertEquals("查询走 7 服", 1, zone7.queries().size());
        assertEquals("8 服的库没被碰", 0, zone8.queries().size());
        assertTrue("SQL 要带 UserId 条件", zone7.queries().get(0).sql().contains("UserId = ?"));
    }

    @Test
    public void legacyFindWithoutUserIdIsRejected() {
        try {
            store.find(1001L);
            fail("没有 userId 的查询在分片模式下必须直接拒绝，不能广播扫全库");
        } catch (UnsupportedOperationException expected) {
            assertTrue("消息要指明必须传 userId：" + expected.getMessage(),
                    expected.getMessage().contains("userId"));
        }
        assertEquals("拒绝时不能碰任何库", 0, zone7.queries().size() + zone8.queries().size());
    }

    @Test
    public void legacyWithdrawWithoutUserIdIsRejected() {
        try {
            store.withdraw(1001L, NOW);
            fail("没有 userId 的撤回在分片模式下必须直接拒绝");
        } catch (UnsupportedOperationException expected) {
            assertTrue(expected.getMessage().contains("userId"));
        }
        assertEquals("拒绝时不能碰任何库", 0, zone7.updates().size() + zone8.updates().size());
    }

    @Test
    public void sameShardReusesTheSameUnderlyingStore() {
        store.insert(mail(1001L, USER_ZONE7));
        store.insert(mail(1002L, USER_ZONE7));

        assertEquals("同一个分片复用同一个底层仓储（标识稳定）", 2, zone7.updates().size());
        assertEquals(0, zone8.updates().size());
    }

    private static Mail mail(long mailId, long userId) {
        return new Mail(mailId, userId, MailType.SYSTEM, "t", "b", List.of(), "gm", "test",
                NOW - 1000L, NOW + 86_400_000L, null, null, null);
    }

    private static UserDbRouteTable routeTable() {
        Set<Integer> all = new LinkedHashSet<Integer>(Arrays.asList(7, 8));
        Map<Integer, Set<Integer>> units = new LinkedHashMap<Integer, Set<Integer>>();
        units.put(70, all);
        return UserDbRouteTable.of(Collections.<Integer, String>emptyMap(), all, units);
    }
}
