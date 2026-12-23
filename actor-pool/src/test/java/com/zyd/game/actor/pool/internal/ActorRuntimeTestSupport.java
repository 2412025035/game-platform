package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorFactory;
import com.zyd.game.actor.pool.ActorIdleTimeoutPolicy;
import com.zyd.game.actor.pool.ActorLifecyclePolicy;
import com.zyd.game.actor.pool.ActorMailboxConfig;
import com.zyd.game.actor.pool.ActorMailboxConfigResolver;
import com.zyd.game.actor.pool.ActorMessage;
import com.zyd.game.actor.pool.ActorLane;
import com.zyd.game.actor.pool.ActorRuntimeStats;
import com.zyd.game.actor.pool.ManagedActor;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 我给 actor runtime 用例写的测试支撑：统一运行时参数、等待工具，以及驱动内部路径的反射入口。
 * <p>
 * 我把反射入口集中放在这里，是因为回收竞态用例必须精确控制“取到邮箱引用 -> 回收摘除 -> 用旧引用提交”的时序，
 * 而那个时序只能从包内私有实现驱动。我拒绝为测试放宽生产代码的可见性 —— 放宽一次，后来的人就会顺着用下去，
 * 封装也就名存实亡。代价是内部字段/方法一改名，用例立刻以 NoSuchField/NoSuchMethod 失败；这正合我意，
 * 静默失效才是灾难（用例还绿着，覆盖其实已经没了）。
 * <p>
 * 本类不含 {@code @Test} 且命名不以 Test 结尾，surefire 不会把它收集成用例。
 */
@SuppressWarnings("unchecked")
final class ActorRuntimeTestSupport {
    /**
     * 单条消息等待执行完成的默认上限（秒）。
     * 我取 20s 而不是几百毫秒：整包并发跑时慢机器上仍要留富余，而正常路径是毫秒级，等不到就说明是真慢或真错。
     */
    static final long MESSAGE_TIMEOUT_SECONDS = 20L;

    private ActorRuntimeTestSupport() {
    }

    /**
     * 我把生命周期钉成 ALWAYS_ALIVE、回收触发器钉成只做周期扫描，再用这个工厂建 runtime。
     * <p>
     * 目的是先把“回收会不会把邮箱摘走”这个变量消掉，专测提交/调度/执行三段。
     * 需要验证回收本身的用例请用 {@link #newRecyclableRuntime}，别在这上面加参数硬撑 ——
     * 一个工厂同时扮演“排除回收”和“启用回收”两种角色时，读用例的人永远猜不到前提是哪一个。
     */
    static ActorRuntime newInMemoryRuntime(
            int maxConcurrentTasks,
            int maxMessagesPerSchedule,
            int readyQueueCapacity,
            int mailboxCapacity
    ) {
        // 生命周期固定 ALWAYS_ALIVE + 只做周期扫描：屏蔽回收相关的干扰，专测提交/调度/执行。
        return ActorRuntime.create(new ActorRuntimeSettings(
                maxConcurrentTasks,
                maxMessagesPerSchedule,
                readyQueueCapacity,
                mailboxCapacity,
                ActorLifecyclePolicy.ALWAYS_ALIVE,
                ActorRuntimeDefaults.MIN_MAILBOX_RECYCLER_CHECK_MS,
                ActorRecycleTriggerPolicy.fixedIntervalOnly()
        ));
    }

    /**
     * 我建这个工厂是为了让“空闲即可回收”真的会发生 —— 需要回收线程自身参与的用例只能用它。
     * <p>
     * 关键点：默认生命周期策略必须启用回收，否则 {@code shouldStartRecyclerThread()} 为 false，
     * 周期回收线程根本不会启动，用例会退化成“什么都没发生也是绿”。
     * 扫描周期我取运行时下限（1s）：比它更短不生效，比它更长只是白等。
     *
     * @param actorFactory 业务 actor 工厂；null 表示全部按无状态 actor 处理
     */
    static ActorRuntime newRecyclableRuntime(int maxConcurrentTasks, int mailboxCapacity, ActorFactory<?> actorFactory) {
        ActorRuntime created = ActorRuntime.create(new ActorRuntimeSettings(
                maxConcurrentTasks,
                64,
                256,
                mailboxCapacity,
                new ActorIdleTimeoutPolicy("test-default-idle-1ms", Duration.ofMillis(1)),
                ActorRuntimeDefaults.MIN_MAILBOX_RECYCLER_CHECK_MS,
                ActorRecycleTriggerPolicy.fixedIntervalOnly()
        ));
        created.setMailboxConfigResolver(idleRecyclableResolver(actorFactory));
        return created;
    }

    /**
     * 我让所有邮箱绑定“空闲 1ms 即可回收”策略：回收路径随时可以把空闲邮箱摘走，用例不必等真实空闲窗口。
     */
    static ActorMailboxConfigResolver idleRecyclableResolver() {
        return actorId -> new ActorMailboxConfig(
                new ActorIdleTimeoutPolicy("test-idle-1ms", Duration.ofMillis(1)),
                1024,
                null,
                null
        );
    }

    /**
     * 我让所有邮箱绑定“永不回收”策略，同时绑定指定的有状态 actor 工厂。
     * <p>
     * 为什么必须有这一份：<b>它与 {@link #idleRecyclableResolver(ActorFactory)} 的唯一区别是“邮箱会不会被摘除”</b>。
     * 空闲回收策略下，一次“批准销毁”的 passivation 收尾（{@code ActorMailbox#finalizePassivation}）
     * 会立刻尝试摘除邮箱；摘除成功后该邮箱的 {@code submit} 一律返回 {@code null}
     * （语义是“邮箱已被回收，调用方需重新获取”），于是任何“passivation 之后还要继续用这个邮箱”的用例都会变成竞态。
     * <p>
     * 我只在测<b>邮箱内部状态机</b>时用它（例如“有新消息时必须重新变回需要保存”）。“邮箱该不该被回收”是另一个问题，
     * 由回收相关用例覆盖 —— 两件事混在一个用例里，失败时根本分不清是被测行为错了还是前提错了。
     */
    static ActorMailboxConfigResolver alwaysAliveResolver(ActorFactory<?> actorFactory) {
        return actorId -> new ActorMailboxConfig(
                ActorLifecyclePolicy.ALWAYS_ALIVE,
                1024,
                null,
                actorFactory
        );
    }

    /**
     * 我在“空闲 1ms 即可回收”之上再绑定有状态 actor 工厂：既测得到 passivation，也测得到回收摘除。
     */
    static ActorMailboxConfigResolver idleRecyclableResolver(ActorFactory<?> actorFactory) {
        return actorId -> new ActorMailboxConfig(
                new ActorIdleTimeoutPolicy("test-idle-1ms", Duration.ofMillis(1)),
                1024,
                null,
                actorFactory
        );
    }

    /**
     * 我从 mailbox 里取出它持有的业务 actor 实例（有状态 actor 用例要断言实例身份）。
     */
    static ManagedActor actorOf(Object mailbox) {
        try {
            Field field = mailbox.getClass().getDeclaredField("actor");
            field.setAccessible(true);
            return (ManagedActor) field.get(mailbox);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("读取 mailbox#actor 失败", e);
        }
    }

    /**
     * 我把 passivation 重试退避门槛清零，让下一次扫描可以立刻重试。
     * <p>
     * 不这么做，用例就得按真实退避时长干等 —— 那既慢又把“退避策略是否生效”这件事绑进了无关用例里。
     */
    static void clearPassivationBackoff(Object mailbox) {
        try {
            Field field = mailbox.getClass().getDeclaredField("passivationRetryAtMillis");
            field.setAccessible(true);
            field.setLong(mailbox, 0L);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("写入 passivationRetryAtMillis 失败", e);
        }
    }

    /**
     * 我把 passivation 的重试闸门设到一个未来的时间点，用来制造「首轮 requestShutdownPassivation 被退避挡住」
     * 这一确定状态（关服等待条件漏检未保存状态的回归用例需要它）。
     */
    static void setPassivationBackoffAt(Object mailbox, long atMillis) {
        try {
            Field field = mailbox.getClass().getDeclaredField("passivationRetryAtMillis");
            field.setAccessible(true);
            field.setLong(mailbox, atMillis);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("写入 passivationRetryAtMillis 失败", e);
        }
    }

    /**
     * 我读 passivation 的连续失败次数：失败被重试吞掉时，这个计数是唯一能证明“它确实失败过”的痕迹。
     */
    static int passivationFailuresOf(Object mailbox) {
        try {
            Field field = mailbox.getClass().getDeclaredField("passivationFailures");
            field.setAccessible(true);
            return (Integer) field.get(mailbox);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("读取 passivationFailures 失败", e);
        }
    }

    /**
     * 我读邮箱的“上次慢时间片告警时间”（0 = 从未告警），用它证明“看门狗确实调用了观测面的告警路径”。
     * <p>
     * 为什么不用日志断言：日志要走异步 appender，抓取本身就不稳，抓不到只能说明“没抓到”，证明不了“没发”。
     * 而这个标记只在告警<b>成功发出</b>后才被抢占写入（见 {@code ActorMailbox#tryMarkSlowSliceWarned}），
     * 所以它是等价且确定性的证据。
     */
    static long slowSliceWarnedAtMillisOf(Object mailbox) {
        try {
            Field field = mailbox.getClass().getDeclaredField("slowSliceWarnedAtMillis");
            field.setAccessible(true);
            return (Long) field.get(mailbox);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("读取 slowSliceWarnedAtMillis 失败", e);
        }
    }

    /**
     * 把邮箱的"时间片开始时间"往前拨，模拟一片已经跑了很久（不真的睡）。
     * <p>
     * 用它测"结束补判"：不依赖看门狗 tick 恰好落在窗口内，也不需要等真实时间。
     */
    static void backdateSliceStart(Object mailbox, long elapsedMillis) {
        try {
            Field field = mailbox.getClass().getDeclaredField("sliceStartedAtMillis");
            field.setAccessible(true);
            field.setLong(mailbox, System.currentTimeMillis() - elapsedMillis);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("回拨 sliceStartedAtMillis 失败", e);
        }
    }

    /**
     * 我做不可中断的毫秒级等待：测试线程被中断时继续等到超时点。
     * <p>
     * 语义要点：不吞掉中断标志（恢复后立刻 interrupt 回去），只是不让它提前结束等待 ——
     * 否则“用例线程被谁中断过”会让等待时长变成随机的。
     */
    static void sleepMillisUninterruptibly(long millis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        long remaining;
        while ((remaining = deadline - System.nanoTime()) > 0L) {
            try {
                TimeUnit.NANOSECONDS.sleep(remaining);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * 我在这里统一关停 runtime：用例之间残留 dispatcher / 回收线程会让后一个用例莫名其妙地飘。
     */
    static void shutdownQuietly(ActorRuntime runtime) {
        if (runtime != null) {
            runtime.shutdownGracefully(1_000L);
        }
    }

    /**
     * 我轮询等待条件成立，最多等 {@code timeoutSeconds} 秒；等到就立刻返回，等不到就失败。
     * <p>
     * <b>为什么我不写固定 sleep</b>：固定 sleep 断言的是“这台机器在这个负载下够快”，而不是“代码行为正确”。
     * 整包并发跑时（多个用例同时占着共享的 GLOBAL runtime），300ms 级的固定等待会偶发不够，
     * 表现是用例<b>飘</b> —— 而飘的用例会让“绿”失去意义：它本身是验证手段，不是被测对象。
     * <p>
     * 上限我取秒级（远大于正常情况下毫秒级的耗时），这样失败时的语义很清楚：是慢，不是错。
     *
     * @param condition      条件（每次轮询调用一次，必须无副作用）
     * @param timeoutSeconds 上限（秒）
     * @return 条件是否在上限内成立
     */
    static boolean waitUntil(java.util.function.BooleanSupplier condition, long timeoutSeconds) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            sleepMillisUninterruptibly(10L);
        }
        return condition.getAsBoolean();
    }

    /**
     * 我读 runtime 的 actorId -> mailbox 映射，用例靠它拿到“当前那个邮箱实例”的引用。
     */
    static Map<String, Object> mailboxMapOf(ActorRuntime runtime) {
        try {
            Field field = ActorRuntime.class.getDeclaredField("mailboxMap");
            field.setAccessible(true);
            return (Map<String, Object>) field.get(runtime);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("读取 mailboxMap 失败", e);
        }
    }

    /**
     * 我读 mailbox 首次创建时绑定的容量（不是配置里的当前值）：容量是建邮箱那一刻定死的，之后改配置不该影响它。
     */
    static int mailboxCapacityOf(Object mailbox) {
        try {
            Field field = mailbox.getClass().getDeclaredField("mailboxCapacity");
            field.setAccessible(true);
            return (Integer) field.get(mailbox);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("读取 mailboxCapacity 失败", e);
        }
    }

    /**
     * 我给邮箱做一份内部状态快照（排障用）：把“为什么它不能被摘除”直接写进断言消息里，
     * 而不是让人回头去猜 running / 队列 / passivation 标记到底是哪一个不满足。
     */
    static String describeMailbox(Object mailbox) {
        if (mailbox == null) {
            return "mailbox=null";
        }
        return "running=" + fieldValue(mailbox, "running")
                + ", inReadyQueue=" + fieldValue(mailbox, "inReadyQueue")
                + ", overflowQueued=" + fieldValue(mailbox, "overflowQueued")
                + ", retired=" + fieldValue(mailbox, "retired")
                + ", passivationRequested=" + fieldValue(mailbox, "passivationRequested")
                + ", passivationApproved=" + fieldValue(mailbox, "passivationApproved")
                + ", stateSavedByPassivation=" + fieldValue(mailbox, "stateSavedByPassivation")
                + ", shutdownPassivationRequested=" + fieldValue(mailbox, "shutdownPassivationRequested")
                + ", hasActor=" + fieldValue(mailbox, "actor");
    }

    private static Object fieldValue(Object target, String name) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            Object value = field.get(target);
            if (value instanceof AtomicBoolean flag) {
                return flag.get();
            }
            if (value instanceof java.util.concurrent.BlockingQueue<?> queue) {
                return "queueSize=" + queue.size();
            }
            return value == null ? "null" : String.valueOf(value);
        } catch (ReflectiveOperationException e) {
            return "?" + name + "?";
        }
    }

    /**
     * 我读“要求回收的邮箱数”（回收器空转短路的依据）。
     * <p>
     * 为什么直接读字段而不是走 {@code ActorRuntimeStats}：我要能在<b>不触发 stats 采集</b>的前提下断言这个数。
     * stats 会顺带采集队列深度等指标，在“提交热路径是否被短路”这类用例里会引入无关的时序噪声。
     */
    static int recyclableMailboxCountOf(ActorRuntime runtime) {
        return ((ActorRuntimeMailboxRecycler) recyclerOf(runtime)).recyclableMailboxCount();
    }

    /**
     * 我读“上一次资源压力触发”的时间戳（0 = 从未触发过）。
     * <p>
     * 这是<b>提交热路径上那次压力判定到底有没有执行</b>的唯一可观测痕迹：判定被短路时它恒为 0，
     * 没被短路时第一次提交就会把它写成当前时间。只看 {@code scannedMailboxes} 是分不出来的 ——
     * 扫描节拍自己的空转短路会把结果盖掉。两条保护指向同一个后果，只有这个时间戳能定位到“是哪一条生效了”。
     */
    static long lastPressureTriggerAtMillisOf(ActorRuntime runtime) {
        try {
            Object recycler = recyclerOf(runtime);
            Field triggerStateField = recycler.getClass().getDeclaredField("triggerState");
            triggerStateField.setAccessible(true);
            Object triggerState = triggerStateField.get(recycler);
            Field lastTriggerField = triggerState.getClass().getDeclaredField("lastPressureTriggerAtMillis");
            lastTriggerField.setAccessible(true);
            return ((java.util.concurrent.atomic.AtomicLong) lastTriggerField.get(triggerState)).get();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("读取压力触发时间失败", e);
        }
    }

    /**
     * 我读“数量触发”状态快照的当前引用（用来断言“这个判定到底有没有跑过”）。
     * <p>
     * 我返回引用而不是数值：判定执行过就会 CAS 出一个<b>新</b>的不可变快照（见 {@code ActorRecycleTriggerState}），
     * 所以“引用没变”等价于“判定一次都没跑”。这样断言不必去反射 record 的访问器，也就能容忍它内部字段演进。
     */
    static Object countTriggerSnapshotOf(ActorRuntime runtime) {
        try {
            Object recycler = recyclerOf(runtime);
            Field triggerStateField = recycler.getClass().getDeclaredField("triggerState");
            triggerStateField.setAccessible(true);
            Object triggerState = triggerStateField.get(recycler);
            Field countTriggerField = triggerState.getClass().getDeclaredField("countTrigger");
            countTriggerField.setAccessible(true);
            return ((java.util.concurrent.atomic.AtomicReference<?>) countTriggerField.get(triggerState)).get();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("读取数量触发状态失败", e);
        }
    }

    /**
     * 我读 runtime 持有的回收器实例（包内可见，便于直接断言它的状态）。
     * <p>
     * 为什么不复用 {@code fieldValue(...)}：那是“诊断用”助手，会把值转成 {@code String}（见其注释），
     * 拿它当字段读取器只会得到一个字符串，后续反射全在 String 上找方法。
     */
    private static Object recyclerOf(ActorRuntime runtime) {
        try {
            Field recyclerField = ActorRuntime.class.getDeclaredField("recycler");
            recyclerField.setAccessible(true);
            return recyclerField.get(runtime);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("读取 recycler 失败", e);
        }
    }

    /**
     * 我驱动一次回收判定：“可回收判定 + 从映射摘除”，返回是否真的回收成功。
     * <p>
     * <b>2026-09-21 的搬迁</b>：回收判定已从 {@code ActorRuntime} 搬到 {@link ActorRuntimeMailboxRecycler}，
     * 我把反射入口跟着搬了过来。这一步不能省 —— 留着旧路径会让本方法在拆分后抛 {@code NoSuchMethod}，
     * 而那正是这套反射入口存在的意义（“内部改名/搬家立刻失败，不静默失效”）。
     */
    static boolean recycleIfEligible(ActorRuntime runtime, String actorId, Object mailbox) {
        try {
            // 我坚持在这里直接读字段、不走 fieldValue(...)：那个助手会把值转成 String（见其实现），
            // 于是这里拿到的是 "recycler" 这个字符串，后续反射就在 String 上找方法、报 NoSuchMethod，
            // 现场看起来像"方法搬丢了"，排查方向会被彻底带偏。
            Field recyclerField = ActorRuntime.class.getDeclaredField("recycler");
            recyclerField.setAccessible(true);
            Object recycler = recyclerField.get(runtime);
            Method method = declaredMethodOrNull(recycler.getClass(), "recycleIfEligible");
            if (method == null) {
                throw new NoSuchMethodException("ActorRuntimeMailboxRecycler#recycleIfEligible");
            }
            method.setAccessible(true);
            return (Boolean) method.invoke(recycler, actorId, mailbox, System.currentTimeMillis());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("调用 recycleIfEligible 失败", e);
        }
    }

    /**
     * 我拿指定邮箱实例直接提交消息，模拟“提交线程已持有旧引用”的那一步。
     *
     * @return 邮箱已退休时返回 null；正常受理时返回 future。
     */
    static Object submitViaMailbox(Object mailbox, ActorMessage<?> message) {
        try {
            Method method = null;
            for (Method candidate : mailbox.getClass().getDeclaredMethods()) {
                if ("submit".equals(candidate.getName())
                        && candidate.getParameterCount() == 1
                        && candidate.getParameterTypes()[0] == ActorMessage.class) {
                    method = candidate;
                }
            }
            if (method == null) {
                throw new NoSuchMethodException("ActorMailbox#submit(ActorMessage)");
            }
            method.setAccessible(true);
            return method.invoke(mailbox, message);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("调用 mailbox#submit 失败", e);
        }
    }

    /**
     * 我读 runtime 实际生效的并发窗口大小（不是配置里写的那个）：窗口会被运行时按核数等条件重算。
     */
    static int maxConcurrentTasksOf(ActorRuntime runtime) {
        try {
            Field field = ActorRuntime.class.getDeclaredField("maxConcurrentTasks");
            field.setAccessible(true);
            return (Integer) field.get(runtime);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("读取 maxConcurrentTasks 失败", e);
        }
    }

    /**
     * 我读 ActorManager 已创建的档位 -> runtime 映射，用来断言“同一个档位只建一次、不同档位不串”。
     */
    static Map<ActorLane, ActorRuntime> runtimesOf(ActorManager manager) {
        try {
            Field field = ActorManager.class.getDeclaredField("runtimes");
            field.setAccessible(true);
            return (Map<ActorLane, ActorRuntime>) field.get(manager);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("读取 ActorManager#runtimes 失败", e);
        }
    }

    private static Method declaredMethodOrNull(Class<?> owner, String name) {
        for (Method method : owner.getDeclaredMethods()) {
            if (name.equals(method.getName())) {
                return method;
            }
        }
        return null;
    }

    /**
     * 我用指定 mailbox 执行器创建 runtime，专门验证“执行器不可用”时的失败收尾路径。
     */
    static ActorRuntime newRuntimeWithMailboxExecutor(
            int maxConcurrentTasks,
            int mailboxCapacity,
            ExecutorService mailboxExecutor
    ) {
        return ActorRuntime.createWithMailboxExecutor(
                new ActorRuntimeSettings(
                        maxConcurrentTasks,
                        32,
                        64,
                        mailboxCapacity,
                        ActorLifecyclePolicy.ALWAYS_ALIVE,
                        ActorRuntimeDefaults.MIN_MAILBOX_RECYCLER_CHECK_MS,
                        ActorRecycleTriggerPolicy.fixedIntervalOnly()
                ),
                mailboxExecutor
        );
    }

    /**
     * 我给单测准备一套内存参数（不启动回收线程时用）。
     */
    static ActorRuntimeSettings inMemorySettings(int maxConcurrentTasks, int maxMessagesPerSchedule, int mailboxCapacity) {
        return new ActorRuntimeSettings(
                maxConcurrentTasks,
                maxMessagesPerSchedule,
                256,
                mailboxCapacity,
                ActorLifecyclePolicy.ALWAYS_ALIVE,
                ActorRuntimeDefaults.MIN_MAILBOX_RECYCLER_CHECK_MS,
                ActorRecycleTriggerPolicy.fixedIntervalOnly()
        );
    }

    /**
     * 我读 runtime 的并发许可剩余量，用来验证失败路径没有把许可泄漏掉。
     */
    static int availablePermitsOf(ActorRuntime runtime) {
        try {
            Field field = ActorRuntime.class.getDeclaredField("permits");
            field.setAccessible(true);
            return ((Semaphore) field.get(runtime)).availablePermits();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("读取 permits 失败", e);
        }
    }

    /**
     * 我直接派发单个邮箱的销毁回调（D3：验证并发下 onDestroy 恰好一次）。
     */
    static void dispatchActorDestroy(ActorRuntime runtime, Object mailbox) {
        try {
            Method method = ActorRuntime.class.getDeclaredMethod("dispatchActorDestroy", ActorMailbox.class);
            method.setAccessible(true);
            method.invoke(runtime, mailbox);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("调用 dispatchActorDestroy 失败", e);
        }
    }

    /**
     * 我直接请求“最后一次 passivation”（D6：验证新消息到达后会被重新武装）。
     *
     * @return 与生产语义一致：true 表示不必再处理（已投递/已退休/已保存且空闲）
     */
    static boolean requestShutdownPassivation(Object mailbox) {
        try {
            Method method = ActorMailbox.class.getDeclaredMethod("requestShutdownPassivation");
            method.setAccessible(true);
            return (Boolean) method.invoke(mailbox);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("调用 requestShutdownPassivation 失败", e);
        }
    }

    /**
     * 我读邮箱的“状态已保存”标记：它决定下一次 passivation 是“再存一次”还是“跳过”。
     */
    static boolean isStateMarkedSaved(Object mailbox) {
        try {
            Field field = ActorMailbox.class.getDeclaredField("stateSavedByPassivation");
            field.setAccessible(true);
            return (Boolean) field.get(mailbox);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("读取 stateSavedByPassivation 失败", e);
        }
    }
}
