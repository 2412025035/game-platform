package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorEntryTestAccess;
import com.zyd.game.actor.pool.ActorKey;
import com.zyd.game.actor.pool.ActorLane;
import com.zyd.game.actor.pool.ActorLifecyclePolicy;
import com.zyd.game.actor.pool.ActorSubjectOfflinePolicy;
import com.zyd.game.actor.pool.ActorTask;
import com.zyd.game.actor.pool.ActorTypeEntry;
import org.junit.After;
import org.junit.Test;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.Assert.assertTrue;

/**
 * <b>端到端：用户在线时其 actor 不被回收，标为离线后必须被回收。</b>
 * <p>
 * 这条用例守的是"用户维度 actor + 在线判据"这条链<b>真的接通</b>：
 * 入口覆写 → 主体策略 → 回收扫描 → 邮箱从索引里摘掉。
 * 只断言"策略怎么答"是不够的 —— 策略答对了但扫描没接上，业务侧看到的现象同样是"内存只涨不降"。
 *
 * <p>
 * <b>与 {@code ActorLifecyclePolicyTest#shouldRecycleOnlyActorWhoseSubjectIsRecyclable} 的区别</b>：
 * 那条用<b>固定</b>的主体判据（一次跑完，可回收的回收、常驻的留下）；
 * 这条验的是<b>状态迁移</b>：同一个 actor 先"在线"（必须留下）、再"离线"（必须被收）。
 * 迁移才是真实场景 —— 判据写死在构造期的话，"用户后来离线了却没人回收"这种缺陷查不出来。
 *
 * <p>
 * <b>为什么这里自己写了一份入口类，而不复用 {@code engine-demo} 的示例</b>：
 * 依赖方向是 {@code engine-demo → engine → actor-virtual}，本模块的测试树看不到 {@code engine-demo}
 * （反向依赖会成环）。所以这里保留一份<b>同形</b>的最小入口（{@link OnlineTrackedEntry}），
 * 与示例的差别只有模块名与判据来源；示例本身见
 * {@code com.zyd.game.engine.demo.actor.UserOnlineLifecycleEntry}。
 */
public class ActorSubjectOnlineTransitionTest {

    /** 扫描周期取运行时下限（1s）：用例要跨过扫描节拍，不能等太久。 */
    private static final long CHECK_MS = ActorRuntimeDefaults.MIN_MAILBOX_RECYCLER_CHECK_MS;
    /** 全程在线的用户。 */
    private static final long ONLINE_SUBJECT = 42L;
    /** 一开始就离线的用户（对照：证明扫描确实在跑，不是"什么都没发生"）。 */
    private static final long OFFLINE_SUBJECT = 77L;
    /** 等待上限：真实调度有抖动，给足余量但不至于挂死。 */
    private static final long WAIT_SECONDS = 15L;

    private ActorRuntime runtime;

    @After
    public void tearDown() {
        ActorRuntimeTestSupport.shutdownQuietly(runtime);
        runtime = null;
    }

    @Test(timeout = 90_000L)
    public void onlineSubjectKeepsItsMailboxUntilItGoesOffline() throws Exception {
        runtime = newRuntime();
        MutableOnlineQuery online = new MutableOnlineQuery(ONLINE_SUBJECT);
        OnlineTrackedEntry entry = new OnlineTrackedEntry(online);
        runtime.setMailboxConfigResolver(actorId -> ActorEntryTestAccess.resolveMailboxConfig(entry, actorId));

        Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);
        String onlineActor = OnlineTrackedEntry.actorId(ONLINE_SUBJECT);
        String offlineActor = OnlineTrackedEntry.actorId(OFFLINE_SUBJECT);
        runtime.submit(onlineActor, (ActorTask) () -> {
        });
        runtime.submit(offlineActor, (ActorTask) () -> {
        });
        assertTrue("预热后两个邮箱都应就位",
                ActorRuntimeTestSupport.waitUntil(() -> mailboxes.size() == 2, 5L));

        // ① 对照：一开始就离线的主体，其 actor 必须被释放 —— 证明扫描与接线都真的在工作。
        //    没有这一条，"在线的不被收"可能只是因为"谁都没被收"（接线根本没接上）。
        assertTrue("离线主体的 actor 必须被回收（否则这条用例证明不了任何事）",
                ActorRuntimeTestSupport.waitUntil(() -> !mailboxes.containsKey(offlineActor), WAIT_SECONDS));

        // ② 在线主体的 actor 必须跨过多个扫描周期仍然在。
        ActorRuntimeTestSupport.sleepMillisUninterruptibly(3 * CHECK_MS);
        assertTrue("用户在线时其 actor 不得被回收", mailboxes.containsKey(onlineActor));

        // ③ 标为离线之后，同一个 actor 必须被回收 —— 这一条才证明"判据是活的"，不是构造期写死的。
        online.setOffline(ONLINE_SUBJECT);
        assertTrue("用户离线后其 actor 必须被回收",
                ActorRuntimeTestSupport.waitUntil(() -> !mailboxes.containsKey(onlineActor), WAIT_SECONDS));
    }

    /**
     * 构造"仅周期扫描 + 档位默认常驻"的 runtime。
     * <p>
     * 档位默认给 {@link ActorLifecyclePolicy#ALWAYS_ALIVE}：这样"被回收"只可能来自入口覆写，
     * 不会与档位默认的功劳混在一起。
     */
    private static ActorRuntime newRuntime() {
        return ActorRuntime.create(new ActorRuntimeSettings(
                4,
                64,
                256,
                64,
                ActorLifecyclePolicy.ALWAYS_ALIVE,
                CHECK_MS,
                ActorRecycleTriggerPolicy.fixedIntervalOnly()
        ));
    }

    /**
     * 同形的入口：用户维度走主体离线策略，其余常驻。
     * <p>
     * 与 {@code engine-demo} 的示例保持同一形状（见类注释），差别只在模块名与判据来源。
     */
    private static final class OnlineTrackedEntry extends ActorTypeEntry {

        private static final String MODULE = "subject_online_transition";
        private static final String TYPE_USER = "user";

        private final MutableOnlineQuery online;

        private OnlineTrackedEntry(MutableOnlineQuery online) {
            super(MODULE, ActorLane.NORMAL, 8);
            this.online = online;
        }

        @Override
        protected ActorLifecyclePolicy mailboxLifecyclePolicyOf(ActorKey actorKey) {
            if (!TYPE_USER.equals(actorKey.variant())) {
                return ActorLifecyclePolicy.ALWAYS_ALIVE;
            }
            return ActorSubjectOfflinePolicy.of("user-online", actorKey.id(), this::isSubjectRecyclable);
        }

        @Override
        protected boolean isSubjectRecyclable(long subjectId) {
            return !online.isOnline(subjectId);
        }

        private static String actorId(long userId) {
            return ActorKey.of(MODULE, TYPE_USER, userId).encode();
        }
    }

    /** 可变的在线表：用来表达"用户从在线变成离线"。 */
    private static final class MutableOnlineQuery {

        private final Set<Long> online = ConcurrentHashMap.newKeySet();

        private MutableOnlineQuery(long... onlineUserIds) {
            for (long userId : onlineUserIds) {
                online.add(userId);
            }
        }

        private void setOffline(long userId) {
            assertTrue("前置：该用户本来应该在线", online.remove(userId));
        }

        private boolean isOnline(long userId) {
            return online.contains(userId);
        }
    }
}
