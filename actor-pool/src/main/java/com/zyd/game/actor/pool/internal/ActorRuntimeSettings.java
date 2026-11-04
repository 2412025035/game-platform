package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorLifecyclePolicy;
import com.zyd.game.actor.pool.ActorRuntimeConfig;

import java.util.Objects;

/**
 * {@link ActorRuntime} 的不可变构造参数集。我用 record 替掉 13 参构造，避免传错位置。
 * <p>
 * 为什么单独成型：runtime 的参数有 7 个（窗口、时间片、两级队列容量、生命周期策略、扫描周期、触发策略），
 * 原来的 13 参构造方法既容易传错位置、也让"测试要造一个自定义 runtime"变成必须复制一长串实参。
 * 现在：
 * <ul>
 *   <li>生产路径由 {@link ActorRuntimeFactory} 从 {@link ActorRuntimeConfig} 一次性装配；</li>
 *   <li>单测直接构造本对象，只声明它关心哪几个参数，其余走默认值。</li>
 * </ul>
 * 所有字段在紧凑构造器里做下限收敛（见各字段说明），运行期只读、不再动态读取配置。
 *
 * @param maxConcurrentTasks     并发窗口：同时在跑的 mailbox 上限（下限 1）
 * @param maxMessagesPerSchedule 时间片：单个 mailbox 一次调度最多消费的消息数（下限 1）
 * @param readyQueueCapacity     中央 ready 队列容量（下限 1）
 * @param mailboxCapacity        单 actor 默认邮箱容量（下限 1）
 * @param defaultLifecyclePolicy 未显式指定时 actor 使用的生命周期策略（{@code null} → {@link ActorLifecyclePolicy#ALWAYS_ALIVE}）
 * @param mailboxRecyclerCheckMs 回收扫描周期（毫秒，下限 {@link ActorRuntimeDefaults#MIN_MAILBOX_RECYCLER_CHECK_MS}）
 * @param recycleTriggerPolicy   回收扫描触发策略（{@code null} → {@link ActorRecycleTriggerPolicy#fixedIntervalOnly()}）；
 *                               不含"关服 passivation"开关 —— 那是框架的硬性语义，不可配置
 */
public record ActorRuntimeSettings(
        int maxConcurrentTasks,
        int maxMessagesPerSchedule,
        int readyQueueCapacity,
        int mailboxCapacity,
        ActorLifecyclePolicy defaultLifecyclePolicy,
        long mailboxRecyclerCheckMs,
        ActorRecycleTriggerPolicy recycleTriggerPolicy
) {
    public ActorRuntimeSettings {
        maxConcurrentTasks = Math.max(1, maxConcurrentTasks);
        maxMessagesPerSchedule = Math.max(1, maxMessagesPerSchedule);
        readyQueueCapacity = Math.max(1, readyQueueCapacity);
        mailboxCapacity = Math.max(1, mailboxCapacity);
        defaultLifecyclePolicy = Objects.requireNonNullElse(
                defaultLifecyclePolicy, ActorRuntimeDefaults.LIFECYCLE_POLICY);
        mailboxRecyclerCheckMs = Math.max(ActorRuntimeDefaults.MIN_MAILBOX_RECYCLER_CHECK_MS, mailboxRecyclerCheckMs);
        recycleTriggerPolicy = Objects.requireNonNullElseGet(
                recycleTriggerPolicy, ActorRecycleTriggerPolicy::fixedIntervalOnly);
    }
}
