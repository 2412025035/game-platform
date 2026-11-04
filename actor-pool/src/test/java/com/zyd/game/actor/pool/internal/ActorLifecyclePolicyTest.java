package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorEntryTestAccess;

import com.zyd.game.actor.pool.ActorIdleTimeoutPolicy;
import com.zyd.game.actor.pool.ActorKey;
import com.zyd.game.actor.pool.ActorLifecyclePolicy;
import com.zyd.game.actor.pool.ActorLifecyclePreset;
import com.zyd.game.actor.pool.ActorRecycleStats;
import com.zyd.game.actor.pool.ActorRecycleTriggerPreset;
import com.zyd.game.actor.pool.ActorRuntimeConfig;
import com.zyd.game.actor.pool.ActorRuntimeConfigTestAccess;
import com.zyd.game.actor.pool.ActorRuntimeProfile;
import com.zyd.game.actor.pool.ActorSubjectOfflinePolicy;
import com.zyd.game.actor.pool.ActorTask;
import com.zyd.game.actor.pool.ModuleActorEntry;

import org.junit.After;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * 生命周期策略层的回归：<b>枚举档位（{@link ActorLifecyclePreset}）+ 参数化实例
 * （{@link ActorIdleTimeoutPolicy}）</b>，以及"配置写枚举名"的解析与回退。
 * <p>
 * 这一层在 2026-09-24 收敛过一次，因此用例逐条守住收敛后的契约：
 * <ol>
 *   <li><b>判定在策略里</b>：{@code canRecycle} 是唯一判据，邮箱只做"忙不忙"的过滤；</li>
 *   <li><b>档位时长只有一份</b>：{@link ActorLifecyclePreset} 里写的时长就是判定的时长
 *       （断言数值本身，而不是断言"是同一个对象"）；</li>
 *   <li><b>配置写枚举名</b>：{@code lifecycle="IDLE_30_MIN"} 解析成该档位；
 *       不认识的名字回退 {@code ALWAYS_ALIVE}（回退必须可见，见
 *       {@code ActorRuntimeConfig#readLifecyclePreset}）；</li>
 *   <li><b>按 actor 定制</b>：入口类覆写 {@code mailboxLifecyclePolicyOf} 就能按
 *       {@code type()} / {@code id()} 分开处理 —— 包括"同 module 同 type、只有 id 不同"
 *       这种从 actorId 推不出维度的场景（维度由业务自己判断，框架不提供"维度"概念）。</li>
 * </ol>
 */
public class ActorLifecyclePolicyTest {
    /**
     * 扫描周期取运行时下限（1s）：用例要跨过扫描节拍，不能等太久。
     */
    private static final long CHECK_MS = ActorRuntimeDefaults.MIN_MAILBOX_RECYCLER_CHECK_MS;
    /**
     * 空闲 1ms 即"允许回收"：让"扫到了就一定会被摘掉"成立。
     */
    private static final Duration IDLE_1MS = Duration.ofMillis(1);
    /**
     * "全服对象"的固定 id（模拟同 module 同 type 下的两种维度）。
     */
    private static final long SERVER_OWNER_ID = 0L;

    private ActorRuntime runtime;

    @After
    public void tearDown() {
        ActorRuntimeTestSupport.shutdownQuietly(runtime);
        runtime = null;
    }

    /**
     * 枚举档位：{@code ALWAYS_ALIVE} 永不回收、也不要求维护活动时间戳；
     * 空闲档位到点才回收。断言的是<b>判定结果</b>，不是内部字段。
     */
    @Test
    public void presetDecidesByItsOwnIdleTimeout() {
        assertFalse("永久保活：无论空闲多久都不回收",
                ActorLifecyclePreset.ALWAYS_ALIVE.canRecycle(1_000_000L, 0L));
        assertFalse("永久保活：不要求维护活动时间戳",
                ActorLifecyclePreset.ALWAYS_ALIVE.needsLastActiveMillis());
        assertFalse("永久保活：isRecycleEnabled 必须是 false（三处短路都靠它）",
                ActorLifecyclePreset.ALWAYS_ALIVE.isRecycleEnabled());

        long timeout = ActorLifecyclePreset.IDLE_5_MIN.idleTimeoutMillis();
        assertEquals("档位时长必须与枚举里写的一致（数字只有这一份）",
                Duration.ofMinutes(5).toMillis(), timeout);
        assertFalse("差 1ms 不能回收",
                ActorLifecyclePreset.IDLE_5_MIN.canRecycle(timeout - 1L, 0L));
        assertTrue("到点必须可回收",
                ActorLifecyclePreset.IDLE_5_MIN.canRecycle(timeout, 0L));
        assertTrue("空闲档位要维护活动时间戳",
                ActorLifecyclePreset.IDLE_5_MIN.needsLastActiveMillis());
    }

    /**
     * 参数化实例：时长由业务给，判定与档位一致；非法参数在构造期就失败。
     */
    @Test
    public void parameterizedPolicyCarriesBusinessProvidedTimeout() {
        ActorLifecyclePolicy policy = new ActorIdleTimeoutPolicy("team-idle-45min", Duration.ofMinutes(45));

        assertEquals("team-idle-45min", policy.name());
        assertFalse("差 1ms 不能回收", policy.canRecycle(Duration.ofMinutes(45).toMillis() - 1L, 0L));
        assertTrue("到点必须可回收", policy.canRecycle(Duration.ofMinutes(45).toMillis(), 0L));
        assertTrue("参数化实例是「要回收」的策略", policy.isRecycleEnabled());

        assertThrowsIllegalArgument(() -> new ActorIdleTimeoutPolicy("  ", Duration.ofMinutes(1)));
        assertThrowsIllegalArgument(() -> new ActorIdleTimeoutPolicy("x", null));
        assertThrowsIllegalArgument(() -> new ActorIdleTimeoutPolicy("x", Duration.ZERO));
        assertThrowsIllegalArgument("小于 1ms 会被截断成 0（等于立刻可回收），必须拒绝",
                () -> new ActorIdleTimeoutPolicy("x", Duration.ofNanos(999_999L)));
    }

    /**
     * 配置解析：{@code lifecycle} 写枚举名 → 对应档位；缺省与未知名字 → {@code ALWAYS_ALIVE}。
     * <p>
     * 未知名字这一条守的是"回退契约"：{@code Preset} 自己的用例证明不了
     * {@code ActorRuntimeConfig} 真的把它用在了默认策略上。
     */
    @Test
    public void configResolvesLifecycleByPresetName() throws Exception {
        assertSame("缺省必须是永久保活", ActorLifecyclePolicy.ALWAYS_ALIVE, policyFromXml(null));
        assertSame("写枚举名必须解析成该档位",
                ActorLifecyclePreset.IDLE_30_MIN, policyFromXml("IDLE_30_MIN"));
        assertSame("不认识的名字必须回退永久保活（并打 WARN）",
                ActorLifecyclePolicy.ALWAYS_ALIVE, policyFromXml("idle_30_min"));
    }

    /**
     * 触发预设同样<b>写枚举名</b>（2026-09-24 去掉了整型编码表）。
     * <p>
     * 为什么必须有用例守住：编码表删除时最容易漏的是"属性名/解析方法还引用旧编码"，
     * 而那种漏改的表现是<b>编译通过</b>（旧枚举的静态方法被删才会编译失败，
     * 只改属性名不会）→ 配置静默回退到默认触发策略，
     * 线上表现为"配了数量/压力通道却一直是 0 次"（见 {@link ActorRecycleStats} 的判据表）。
     */
    @Test
    public void configResolvesTriggerByPresetName() throws Exception {
        assertSame("缺省必须是周期 + 数量（HYBRID_INTERVAL_AND_COUNT）",
                ActorRecycleTriggerPreset.HYBRID_INTERVAL_AND_COUNT, triggerFromXml(null));
        assertSame("写枚举名必须解析成该预设",
                ActorRecycleTriggerPreset.FIXED_INTERVAL_ONLY, triggerFromXml("FIXED_INTERVAL_ONLY"));
        assertSame("不认识的名字必须回退默认预设（并打 WARN）",
                ActorRecycleTriggerPreset.HYBRID_INTERVAL_AND_COUNT, triggerFromXml("fixed_interval_only"));
    }

    /**
     * <b>核心用例</b>：同一个 module、同一个 type，两种策略只靠 id 区分
     * （{@code policytest:prop:123} 走空闲回收、{@code policytest:prop:0} 永久保活）。
     * <p>
     * 为什么必须有它：这正是"维度不能从 actorId 推断"的场景（{@code A:prop:123} 是用户属性、
     * {@code A:prop:0} 是全服属性），所以维度由入口类自己判断 ——
     * 用例证明"按 id 分开处理"这件事在覆写点里表达得出来。
     */
    @Test(timeout = 60_000L)
    public void shouldSeparatePoliciesByActorIdWithinSameModuleAndType() throws Exception {
        runtime = newRuntime(ActorLifecyclePolicy.ALWAYS_ALIVE);
        ByIdEntry entry = new ByIdEntry();
        runtime.setMailboxConfigResolver(actorId -> ActorEntryTestAccess.resolveMailboxConfig(entry, actorId));

        Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);
        String recycledActorId = ByIdEntry.actorId(123L);
        String keptActorId = ByIdEntry.actorId(SERVER_OWNER_ID);
        runtime.submit(recycledActorId, (ActorTask) () -> {
        });
        runtime.submit(keptActorId, (ActorTask) () -> {
        });
        assertTrue("预热后两个邮箱都应就位",
                ActorRuntimeTestSupport.waitUntil(() -> mailboxes.size() == 2, 5L));

        assertTrue("按 id 判定为空闲可回收的那个必须被回收",
                ActorRuntimeTestSupport.waitUntil(() -> !mailboxes.containsKey(recycledActorId), 15L));
        assertTrue("同 module 同 type、但被判为永久保活的那个不得被回收",
                mailboxes.containsKey(keptActorId));
    }

    /**
     * 入口覆写压过档位默认（档位默认是可回收的，覆写返回 {@code ALWAYS_ALIVE}）。
     */
    @Test(timeout = 60_000L)
    public void shouldLetEntryOverrideProfileDefault() throws Exception {
        runtime = newRuntime(new ActorIdleTimeoutPolicy("profile-idle-1ms", IDLE_1MS));
        ByIdEntry entry = new ByIdEntry();
        runtime.setMailboxConfigResolver(actorId -> ActorEntryTestAccess.resolveMailboxConfig(entry, actorId));

        Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);
        String keptActorId = ByIdEntry.actorId(SERVER_OWNER_ID);
        runtime.submit(keptActorId, (ActorTask) () -> {
        });
        assertTrue("预热后邮箱应就位", ActorRuntimeTestSupport.waitUntil(() -> mailboxes.size() == 1, 5L));

        ActorRuntimeTestSupport.sleepMillisUninterruptibly(2 * CHECK_MS);
        assertTrue("入口返回 ALWAYS_ALIVE 时必须压过档位默认（不得被回收）",
                mailboxes.containsKey(keptActorId));
    }

    /**
     * 不覆写（默认返回 {@code null}）→ 走档位默认。
     */
    @Test(timeout = 60_000L)
    public void shouldFallBackToProfileDefaultWhenEntryDoesNotDeclarePolicy() throws Exception {
        runtime = newRuntime(new ActorIdleTimeoutPolicy("profile-idle-1ms", IDLE_1MS));
        UndeclaredEntry entry = new UndeclaredEntry();
        runtime.setMailboxConfigResolver(actorId -> ActorEntryTestAccess.resolveMailboxConfig(entry, actorId));

        Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);
        String actorId = UndeclaredEntry.actorId(1L);
        runtime.submit(actorId, (ActorTask) () -> {
        });
        assertTrue("预热后邮箱应就位", ActorRuntimeTestSupport.waitUntil(() -> mailboxes.size() == 1, 5L));

        assertTrue("入口不表态时必须走档位默认（这里是空闲 1ms → 回收）",
                ActorRuntimeTestSupport.waitUntil(() -> !mailboxes.containsKey(actorId), 15L));
    }

    /**
     * 主体离线回收：<b>判据完全来自业务</b>，框架不看 actor 的活动时间。
     */
    @Test
    public void subjectOfflinePolicyDecidesOnlyByBusinessPredicate() {
        AtomicBoolean subjectRecyclable = new AtomicBoolean(false);
        ActorLifecyclePolicy policy = ActorSubjectOfflinePolicy.of(
                "user-offline-5min", 7L, id -> id == 7L && subjectRecyclable.get());

        assertFalse("业务说不能回收时不得回收", policy.canRecycle(1_000_000L, 1_000_000L));
        subjectRecyclable.set(true);
        assertTrue("业务说可以回收时必须回收（与 actor 空闲多久无关）",
                policy.canRecycle(1_000_000L, 1_000_000L));
        assertFalse("不读最后活动时间（提交热路径可以省掉那次原子写）", policy.needsLastActiveMillis());
        assertTrue("主体离线回收是「要回收」的策略", policy.isRecycleEnabled());

        assertThrowsIllegalArgument(() -> ActorSubjectOfflinePolicy.of("  ", 1L, id -> true));
        assertThrowsIllegalArgument(() -> ActorSubjectOfflinePolicy.of("x", 1L, null));
    }

    /**
     * <b>核心用例（维度控制 + 留空方法）</b>：入口类按 id 分主体，主体判据由业务实现
     * （{@link ModuleActorEntry#isSubjectRecyclable(long)}）。
     * <p>
     * 期望：业务判为"可回收"的主体，其 actor 被回收；同 module 同 type 的另一个（判为常驻）留下。
     * 这就是"维度控制能力 + 主体离线判据"的完整形状 ——
     * 框架不提供维度枚举、也不维护在线表，判据由业务在覆写里给出。
     */
    @Test(timeout = 60_000L)
    public void shouldRecycleOnlyActorWhoseSubjectIsRecyclable() throws Exception {
        runtime = newRuntime(ActorLifecyclePolicy.ALWAYS_ALIVE);
        SubjectEntry entry = new SubjectEntry(123L);
        runtime.setMailboxConfigResolver(actorId -> ActorEntryTestAccess.resolveMailboxConfig(entry, actorId));

        Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);
        String recyclableActorId = SubjectEntry.actorId(123L);
        String keptActorId = SubjectEntry.actorId(456L);
        runtime.submit(recyclableActorId, (ActorTask) () -> {
        });
        runtime.submit(keptActorId, (ActorTask) () -> {
        });
        assertTrue("预热后两个邮箱都应就位",
                ActorRuntimeTestSupport.waitUntil(() -> mailboxes.size() == 2, 5L));

        assertTrue("业务判为可回收的主体，其 actor 必须被回收",
                ActorRuntimeTestSupport.waitUntil(() -> !mailboxes.containsKey(recyclableActorId), 15L));
        assertTrue("业务判为不可回收的主体，其 actor 不得被回收", mailboxes.containsKey(keptActorId));
    }

    /**
     * <b>留空方法默认不回收</b>：业务没实现 {@code isSubjectRecyclable} 时，
     * 主体离线回收不会生效（安全侧：宁可漏收，不误删在线用户的数据）。
     * <p>
     * 这条同时说明"必须显式接线"：判据只在业务把本方法接进
     * {@code mailboxLifecyclePolicyOf} 时才会被用到。
     */
    @Test(timeout = 60_000L)
    public void shouldNotRecycleWhenSubjectHookLeftEmpty() throws Exception {
        runtime = newRuntime(ActorLifecyclePolicy.ALWAYS_ALIVE);
        EmptyHookEntry entry = new EmptyHookEntry();
        runtime.setMailboxConfigResolver(actorId -> ActorEntryTestAccess.resolveMailboxConfig(entry, actorId));

        Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);
        String actorId = EmptyHookEntry.actorId(9L);
        runtime.submit(actorId, (ActorTask) () -> {
        });
        assertTrue("预热后邮箱应就位", ActorRuntimeTestSupport.waitUntil(() -> mailboxes.size() == 1, 5L));

        ActorRuntimeTestSupport.sleepMillisUninterruptibly(2 * CHECK_MS);
        assertTrue("留空实现（默认 false）时必须不回收", mailboxes.containsKey(actorId));
    }

    /**
     * 构造"仅周期扫描 + 指定档位默认策略"的 runtime。
     */
    private static ActorRuntime newRuntime(ActorLifecyclePolicy defaultPolicy) {
        return ActorRuntime.create(new ActorRuntimeSettings(
                4,
                64,
                256,
                64,
                defaultPolicy,
                CHECK_MS,
                ActorRecycleTriggerPolicy.fixedIntervalOnly()
        ));
    }

    /**
     * 用给定的 {@code lifecycle} 属性解析一份最小可用的配置。
     *
     * @param presetName 属性值；{@code null} 表示不写该属性
     */
    private static ActorLifecyclePolicy policyFromXml(String presetName) throws Exception {
        String lifecycleAttr = presetName == null ? "" : " lifecycle=\"" + presetName + "\"";
        String xml = "<ActorRuntimeConfig>"
                + "<Common/>"
                + "<Global" + lifecycleAttr + "/>"
                + "<Sworn/>"
                + "</ActorRuntimeConfig>";
        ActorRuntimeConfig config = ActorRuntimeConfigTestAccess.parse(
                new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        return ActorRuntimeConfig.resolveLifecyclePolicy(config.profileConfig(ActorRuntimeProfile.GLOBAL));
    }

    /**
     * 用给定的 {@code recycleTrigger} 属性解析出触发预设（不写 = 默认）。
     *
     * @param presetName 属性值；{@code null} 表示不写该属性
     */
    private static ActorRecycleTriggerPreset triggerFromXml(String presetName) throws Exception {
        String triggerAttr = presetName == null ? "" : " recycleTrigger=\"" + presetName + "\"";
        String xml = "<ActorRuntimeConfig>"
                + "<Common/>"
                + "<Global" + triggerAttr + "/>"
                + "<Sworn/>"
                + "</ActorRuntimeConfig>";
        ActorRuntimeConfig config = ActorRuntimeConfigTestAccess.parse(
                new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        return config.profileConfig(ActorRuntimeProfile.GLOBAL).recycleTriggerPreset();
    }

    /**
     * 按 <b>id</b> 声明策略的入口：同一个 module、同一个 type，靠 id 语义区分
     * （{@code SERVER_OWNER_ID} = 全服对象，永久保活；其余 = 某个用户的临时对象，空闲 1ms 可回收）。
     */
    private static final class ByIdEntry extends ModuleActorEntry {
        private static final String MODULE = "policytest-byid";
        private static final String TYPE = "prop";

        private ByIdEntry() {
            super(MODULE, ActorRuntimeProfile.GLOBAL, 8);
        }

        @Override
        protected ActorLifecyclePolicy mailboxLifecyclePolicyOf(ActorKey actorKey) {
            return actorKey.id() == SERVER_OWNER_ID
                    ? ActorLifecyclePolicy.ALWAYS_ALIVE
                    : new ActorIdleTimeoutPolicy("user-prop-idle-1ms", IDLE_1MS);
        }

        private static String actorId(long id) {
            return ActorKey.of(MODULE, TYPE, id).encode();
        }
    }

    /**
     * 按 <b>主体判据</b>决定策略的入口：{@link ModuleActorEntry#isSubjectRecyclable(long)}
     * 就是"留空方法"，这里由业务实现它（模拟"该用户离线满 5 分钟"）。
     */
    private static final class SubjectEntry extends ModuleActorEntry {
        private static final String MODULE = "policytest-subject";
        private static final String TYPE = "prop";
        /**
         * 业务侧"现在可回收"的主体（其它主体判为常驻）。
         */
        private final long recyclableSubjectId;

        private SubjectEntry(long recyclableSubjectId) {
            super(MODULE, ActorRuntimeProfile.GLOBAL, 8);
            this.recyclableSubjectId = recyclableSubjectId;
        }

        @Override
        protected ActorLifecyclePolicy mailboxLifecyclePolicyOf(ActorKey actorKey) {
            return ActorSubjectOfflinePolicy.of(
                    "user-offline-5min", actorKey.id(), this::isSubjectRecyclable);
        }

        @Override
        protected boolean isSubjectRecyclable(long subjectId) {
            return subjectId == recyclableSubjectId;
        }

        private static String actorId(long id) {
            return ActorKey.of(MODULE, TYPE, id).encode();
        }
    }

    /**
     * 接上了主体离线策略、但<b>没实现</b> {@code isSubjectRecyclable}（用默认的"不回收"）。
     */
    private static final class EmptyHookEntry extends ModuleActorEntry {
        private static final String MODULE = "policytest-emptyhook";
        private static final String TYPE = "prop";

        private EmptyHookEntry() {
            super(MODULE, ActorRuntimeProfile.GLOBAL, 8);
        }

        @Override
        protected ActorLifecyclePolicy mailboxLifecyclePolicyOf(ActorKey actorKey) {
            return ActorSubjectOfflinePolicy.of(
                    "user-offline-5min", actorKey.id(), this::isSubjectRecyclable);
        }

        private static String actorId(long id) {
            return ActorKey.of(MODULE, TYPE, id).encode();
        }
    }

    /**
     * 不覆写 {@code mailboxLifecyclePolicyOf} 的入口（默认 = 不表态）。
     */
    private static final class UndeclaredEntry extends ModuleActorEntry {
        private static final String MODULE = "policytest-undeclared";
        private static final String TYPE = "prop";

        private UndeclaredEntry() {
            super(MODULE, ActorRuntimeProfile.GLOBAL, 8);
        }

        private static String actorId(long id) {
            return ActorKey.of(MODULE, TYPE, id).encode();
        }
    }

    /**
     * 断言抛出 {@link IllegalArgumentException}。
     * <p>
     * 不用 JUnit 4.13 的 {@code Assert.assertThrows}：本模块的 junit 依赖钉在 4.12
     * （见模块 {@code copilot-instructions.md} §六·二的实测事故），用 4.13 才有的 API
     * 会在 {@code mvn package} 时编译失败。
     */
    private static void assertThrowsIllegalArgument(Runnable action) {
        assertThrowsIllegalArgument(null, action);
    }

    private static void assertThrowsIllegalArgument(String message, Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError(
                message == null ? "期望 IllegalArgumentException，但没有抛出" : message);
    }
}
