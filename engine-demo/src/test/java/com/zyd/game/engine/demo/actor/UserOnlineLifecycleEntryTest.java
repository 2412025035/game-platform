package com.zyd.game.engine.demo.actor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.Test;

import com.zyd.game.actor.ActorKey;
import com.zyd.game.actor.ActorLifecyclePolicy;

/**
 * 示例接线本身的语义：<b>在线不回收 / 离线才回收</b>，以及"不该跟着用户走的 actor 别接错"。
 * <p>
 * 这三条断言就是这个需求的全部判据：
 * <ol>
 *   <li>{@link #onlineUserIsNotRecyclable()} —— 用户在线时，其用户维度 actor 的策略说"不可回收"；</li>
 *   <li>{@link #offlineUserBecomesRecyclable()} —— 用户离线后，同一个 actor 变成"可回收"；</li>
 *   <li>{@link #serverOwnedActorIsAlwaysAlive()} —— 非用户维度 / 全服对象 id 的 actor
 *       走 {@code ALWAYS_ALIVE}，不会因为"某个用户离线"被误收。</li>
 * </ol>
 * <p>
 * <b>本用例只断言"策略怎么答"，不断言"邮箱真的被摘掉"</b>：后者需要真实 runtime 与回收扫描，
 * 而那些类型（{@code ActorRuntime} / {@code ActorManager}）在 {@code com.zyd.game.actor.internal}
 * 里、<b>没有导出</b>，本模块拿不到（这是有意的边界，见 {@code package-info}）。
 * 端到端的"在线时邮箱一直在、标离线后被摘除"由 {@code actor-virtual} 的
 * {@code ActorSubjectOnlineTransitionTest} 守着。
 */
public class UserOnlineLifecycleEntryTest {

    /** 判定用的"现在"与"最后活动时间"：本策略不读后者（{@code needsLastActiveMillis()=false}），传什么都不影响。 */
    private static final long NOW = 1_000_000L;
    private static final long LAST_ACTIVE = 0L;

    @Test
    public void onlineUserIsNotRecyclable() {
        MutableOnlineQuery online = new MutableOnlineQuery(42L);
        UserOnlineLifecycleEntry entry = new UserOnlineLifecycleEntry(online);

        ActorLifecyclePolicy policy = entry.mailboxLifecyclePolicyOf(UserOnlineLifecycleEntry.userKey(42L));

        assertTrue("在线用户的策略必须启用回收通道（否则它永远不会被回收，包括离线之后）",
                policy.isRecycleEnabled());
        assertFalse("用户在线时不得回收其 actor，实际策略=" + policy.name(),
                policy.canRecycle(NOW, LAST_ACTIVE));
        assertFalse("本策略不该要求维护活动时间戳（在线用户可能长时间沉默）",
                policy.needsLastActiveMillis());
    }

    @Test
    public void offlineUserBecomesRecyclable() {
        MutableOnlineQuery online = new MutableOnlineQuery(42L);
        UserOnlineLifecycleEntry entry = new UserOnlineLifecycleEntry(online);
        ActorKey key = UserOnlineLifecycleEntry.userKey(42L);

        assertFalse("前置：在线时不可回收", entry.mailboxLifecyclePolicyOf(key).canRecycle(NOW, LAST_ACTIVE));

        online.setOffline(42L);

        assertTrue("用户离线后必须变成可回收（否则这个接线等于把回收关掉了）",
                entry.mailboxLifecyclePolicyOf(key).canRecycle(NOW, LAST_ACTIVE));
    }

    @Test
    public void serverOwnedActorIsAlwaysAlive() {
        MutableOnlineQuery online = new MutableOnlineQuery();
        UserOnlineLifecycleEntry entry = new UserOnlineLifecycleEntry(online);

        assertSame("非 user 类型走常驻档位", ActorLifecyclePolicy.ALWAYS_ALIVE,
                entry.mailboxLifecyclePolicyOf(UserOnlineLifecycleEntry.serverKey("config")));
        assertSame("id 为全服所有者时同样常驻（同 module 同 type、只有 id 语义不同）",
                ActorLifecyclePolicy.ALWAYS_ALIVE,
                entry.mailboxLifecyclePolicyOf(UserOnlineLifecycleEntry.userKey(UserOnlineLifecycleEntry.SERVER_OWNER_ID)));

        // 反向：这两个 actor 都不该被"某个用户离线"牵连
        assertEquals("常驻档位不启用回收通道", false,
                ActorLifecyclePolicy.ALWAYS_ALIVE.isRecycleEnabled());
    }

    /** 可变的在线表：用来模拟"用户从在线变成离线"。 */
    private static final class MutableOnlineQuery implements UserOnlineQuery {

        private final Set<Long> online = ConcurrentHashMap.newKeySet();

        private MutableOnlineQuery(long... onlineUserIds) {
            for (long userId : onlineUserIds) {
                online.add(userId);
            }
        }

        private void setOffline(long userId) {
            assertTrue("前置：该用户本来应该在线", online.remove(userId));
        }

        @Override
        public boolean isOnline(long userId) {
            return online.contains(userId);
        }
    }
}
