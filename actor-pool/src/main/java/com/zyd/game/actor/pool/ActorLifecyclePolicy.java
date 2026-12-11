package com.zyd.game.actor.pool;

import com.zyd.game.actor.pool.internal.ActorMailbox;

import com.zyd.game.actor.pool.internal.ActorRuntimeMailboxRecycler;

/**
 * Actor 生命周期策略。我只让它回答一个问题：<b>这个 actor 现在能不能被回收</b>。
 * <h2>两种实现（各有自己的文件）</h2>
 * <ul>
 *   <li>{@link ActorLifecyclePreset}（<b>枚举</b>）：常见档位，一个常量一种策略，
 *       时长与判定都写在枚举里。{@code actor_runtime.xml} 里写的名字就是它的常量名；</li>
 *   <li>{@link ActorIdleTimeoutPolicy}（参数化）：业务要别的空闲时长时用它
 *       （不必为了一个 45 分钟往枚举里塞常量）；</li>
 *   <li>{@link ActorSubjectOfflinePolicy}（参数化）：判据是"<b>主体（用户）</b>能不能被回收"，
 *       由业务实现（{@code ActorTypeEntry#isSubjectRecyclable(long)} 是留空方法）。</li>
 * </ul>
 * 为什么这样分：常见档位写进枚举 → 清单可见（{@code ActorLifecyclePreset.values()}）、
 * 名字写错编译期就报错、加档位只改一个文件；而"每个业务各不相同的时长"用参数化实例表达。
 * <h2>判定逻辑在策略里，不在邮箱里</h2>
 * {@link ActorMailbox} 只调 {@link #canRecycle(long, long)}，它<b>不再</b>有
 * "哪个策略怎么判"的分支 —— 新增一种策略只加一个实现类，邮箱不用动。
 * <p>
 * <b>为什么不再用"一个接口 + 一堆工厂方法 + 一张编码表"</b>（2026-09-24 收敛）：
 * 那套写法把"有哪些策略"藏在工厂方法里，XML 只能另立一张编码表来引用它们，
 * 于是"加一个策略"要动两个文件、"配置写错"只能靠运行期 WARN 才发现。
 * 现在"策略清单"就是 {@link ActorLifecyclePreset} 这个枚举。
 * <h2>回收判定的语义边界（最容易误读，写在这里）</h2>
 * <ul>
 *   <li>命中只是"<b>允许</b>回收"，不是"立刻消失"：邮箱忙（执行中 / 在队列里 / 有积压）时不回收，
 *       所以实际摘除时刻 = 命中时刻 + 等空闲 + passivation（若持状态）+ 扫描延迟；</li>
 *   <li>持状态的 actor 先走 passivation（业务落库），失败则退避重试 —— <b>不会丢状态</b>。</li>
 * </ul>
 * <p>
 * <b>维度识别与在线判断都由业务实现</b>：{@code ActorTypeEntry#isSubjectRecyclable(long)}
 * 是留空方法（默认不回收），配合 {@link ActorSubjectOfflinePolicy} 使用；
 * "框架要不要维护一张在线表"已决定为 <b>不做</b>
 * （2026-09-24，理由与代价见 {@code actor-stateful-design.md} §25.7）。
 * <p>
 * <b>可抄的完整接线</b>（"用户在线就不回收"）：
 * {@code game-platform/engine-demo/.../demo/actor/UserOnlineLifecycleEntry.java}。
 */
public interface ActorLifecyclePolicy {

    /**
     * 永久保活的别名。我留它是因为"最常用"值得一个更短的写法，语义与 {@link ActorLifecyclePreset#ALWAYS_ALIVE} 相同。
     * <p>
     * 这是<b>默认策略</b>（{@code actor_runtime.xml} 的 {@code lifecycle="ALWAYS_ALIVE"}）：
     * 内存随 actor 数单调增长（实测约 1KB/actor），代价是内存而不是数据丢失。
     */
    ActorLifecyclePolicy ALWAYS_ALIVE = ActorLifecyclePreset.ALWAYS_ALIVE;

    /**
     * 现在能不能回收。我要求实现自己判：判据可能来自主体状态，框架不该替它猜。
     *
     * @param nowMillis        当前时间（毫秒）
     * @param lastActiveMillis 该邮箱最后一次活动的时间（毫秒）
     * @return true = <b>允许</b>回收（不等于立刻摘除，见类注释的语义边界）
     */
    boolean canRecycle(long nowMillis, long lastActiveMillis);

    /**
     * 策略名。我把它打进日志，好让"这个 actor 为什么没被回收"能从日志直接读出来。
     */
    String name();

    /**
     * 该策略是否要求回收。我用它决定"要不要启动回收线程"：不要求回收时连线程都不建。
     * <p>
     * 它是三处判断的唯一依据：回收线程是否按需启动（{@code ActorRuntimeMailboxRecycler#neededFor}）、
     * 回收面是否需要工作（空转短路的计数登记）、以及 {@link ActorMailbox#canRecycle} 的快速短路。
     * 保留成接口上的一个谓词（而不是各处写 {@code == ALWAYS_ALIVE}），
     * 是为了让"什么算不需要回收"只有一个答案。
     */
    default boolean isRecycleEnabled() {
        return true;
    }

    /**
     * 是否需要维护"最后活动时间"。我让 {@link ActorMailbox} 据此省掉提交热路径上的一次原子写。
     * <p>
     * 只有不回收的策略可以返回 false —— 那时没有任何判定会读这个时间戳。
     */
    default boolean needsLastActiveMillis() {
        return true;
    }
}