package com.zyd.game.actor.pool;

/**
 * 框架托管的有状态 actor 基类。我保证它的字段只在该 actor 自己的串行上下文中被访问，业务不必加锁。
 * <p>
 * 内部属性直接写成子类字段；框架保证这些字段<b>只会在该 actor 自己的串行上下文</b>中被访问
 * （消息体、passivation 回调），因此业务侧修改内部属性不需要任何锁。
 * <p>
 * 状态“可丢性”由子类通过重写钩子决定，框架不预设持久化策略：
 * <table border="1">
 *   <caption>钩子组合与语义</caption>
 *   <tr><th>重写情况</th><th>语义</th></tr>
 *   <tr><td>什么都不重写</td><td>状态可丢：回收时框架投递一次 passivation，默认实现直接返回 DESTROY，
 *       因此不需要业务写任何代码（真正"零开销"的只有无状态模块：它们连这一步都不会发生）</td></tr>
 *   <tr><td>只重写 {@link #onDestroy()}</td><td>状态可丢，但需要释放句柄/注销监听等不可复用资源</td></tr>
 *   <tr><td>{@link #onPassivate()} 返回 {@link PassivationOutcome#DESTROY}</td>
 *       <td>回收前先落库/快照，成功后允许销毁</td></tr>
 *   <tr><td>{@link #onPassivate()} 返回 {@link PassivationOutcome#RETRY_LATER}</td>
 *       <td>落库失败等场景：保留 actor，退避后重试</td></tr>
 * </table>
 * <p>
 * 使用铁律（违反必然导致并发问题或数据丢失）：
 * <ol>
 *   <li><b>状态不得逃逸出 actor</b>：不要从 {@link ActorQuery} 返回 actor 自身或可变内部状态，
 *       应返回不可变快照/DTO；不要把 {@code this} 注册给外部监听器。</li>
 *   <li><b>异步回调里禁止直接改内部属性</b>：{@code invoke(...).thenAccept(...)} 的 lambda 不在 actor
 *       上下文中执行，必须改为重新投递一条消息。</li>
 *   <li><b>消息体内不要阻塞等待其他 actor 的结果</b>（会占用并发窗口，互相等待时还会互相饿死）。</li>
 * </ol>
 */
public abstract class ManagedActor {
    /**
     * 首次收到消息前调用一次。我保证 exactly-once，所以这里适合做"只做一次"的初始化。
     * <p>
     * 由框架在自己 actor 的串行上下文中调用（懒创建，保证 exactly-once）；
     * 若抛出异常，该条消息会失败，状态保持未创建，后续消息会重新尝试初始化。
     */
    public void onCreate() {
    }

    /**
     * passivation 回调。我在<b>actor 自己的串行上下文中</b>调它，业务可以在这里安全落库、写快照。
     * <p>
     * 因为运行在串行上下文，业务可以在此安全地改内部属性、落库、写快照，不需要加锁，
     * 也不会阻塞回收线程（回收线程只负责投递这条内部消息）。
     * <p>
     * 默认实现返回 {@link PassivationOutcome#DESTROY}，表示“状态可丢，直接允许回收”，
     * 业务代码一行都不用写。
     *
     * @return {@link PassivationOutcome#DESTROY} 允许回收；
     * {@link PassivationOutcome#RETRY_LATER} 暂不回收（例如落库失败），框架退避后重试。
     */
    public PassivationOutcome onPassivate() {
        return PassivationOutcome.DESTROY;
    }

    /**
     * 最终销毁回调。我在 mailbox 已摘除、许可已释放之后调它，所以这里不该再提交新消息。
     * <p>
     * 时序保证：<b>在提交锁之外、不占用并发窗口（permit 已释放）</b>执行，并且不在回收线程上执行。
     * 适合释放文件句柄、注销监听、清理监控项等“不可复用”的资源。
     * <p>
     * 语义边界：这是<b>通知</b>而非“保存”时机 —— 不保证送达（进程退出即丢），
     * 也不保证与“同 actorId 的新实例创建”之间的顺序，业务不得依赖该回调做状态持久化。
     */
    public void onDestroy() {
    }
}