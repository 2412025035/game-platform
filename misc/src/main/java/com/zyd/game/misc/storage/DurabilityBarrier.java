package com.zyd.game.misc.storage;

/**
 * <b>跨模式提交的屏障</b>：写「立即表」之前，先把同一 owner 在「快照表」里的待落库内容刷掉。
 *
 * <h2>为什么需要它</h2>
 * 一个业务步骤可能同时改两种模式的表。典型例子是邮件领取：物品余额是快照表（缓存权威），
 * 邮件的「已领取」是立即表（跨进程可见）。如果先标「已领」、而余额还在缓存里，
 * 进程崩溃后邮件已领、物品没到账，且没有任何记录可以重放 —— 玩家资产静默丢失。
 *
 * <p>所以规则是：<b>延迟侧先落库，再写立即侧</b>。本接口就是「落库」那一步，
 * 由拥有快照的模块实现（通常直接委托给 {@code SnapshotStore.flushOwner}）。
 *
 * <h2>调用约束</h2>
 * <ul>
 *   <li>必须在<b>该 owner 的串行上下文</b>里调用（与快照的写约束一致）；</li>
 *   <li>失败必须抛：调用方据此放弃立即写（邮件保持未领，玩家可以重试），
 *       不能吞掉后继续标已领；</li>
 *   <li>它是低频入口（例如每次领取一封邮件一次），不是热路径的同步刷库口 ——
 *       热路径仍然只改缓存。</li>
 * </ul>
 *
 * @param <K> owner 键（例如 userId）
 */
@FunctionalInterface
public interface DurabilityBarrier<K> {

    /**
     * 把该 owner 在延迟表里的待落库内容刷掉。
     *
     * @param owner owner 键
     * @return {@code true} = 这次确实写了；{@code false} = 本来就没有待落库内容
     * @throws RuntimeException 写失败（调用方不得继续写立即表）
     */
    boolean flushOwner(K owner);
}
