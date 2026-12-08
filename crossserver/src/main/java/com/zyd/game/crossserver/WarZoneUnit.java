package com.zyd.game.crossserver;

import com.zyd.game.actor.ActorKey;

/**
 * 一个逻辑战区的业务单元：<b>该组全部内存状态与处理逻辑的归属</b>。
 *
 * <p><b>为什么按组实例化，而不是一个玩法一个单例</b>：同一台跨服进程可能同时扛着「活动 A 的
 * 1~10 服」与「11~20 服」。它们的状态、定时器、结算互不相干；做成单例就得在每个方法里
 * 按组号手工分桶，而漏掉一处就是一个跨组串数据的事故。用类型强制「一组一个实例」，
 * 串数据在结构上不可能发生。
 *
 * <p><b>生命周期回调的语义</b>（调用顺序由 {@link VersionSlot} 保证）：
 * <ul>
 *   <li>{@link #onLoad()}：装载（从共享库恢复）；此时尚未接客；</li>
 *   <li>{@link #onDraining()}：进入收尾 —— <b>停止接受新的对局/写入</b>，但允许把已开始的结算跑完；</li>
 *   <li>{@link #onFlushBeforeHandoff()}：刷库（{@code DurabilityBarrier}）；
 *       正常交接与关服前都会调用，异常必须抛出（吞掉会让「以为刷了」变成丢数据）；</li>
 *   <li>{@link #onUnload()}：释放内存与定时器；之后不得再写库。</li>
 * </ul>
 *
 * <p><b>{@link #onFenced()}</b> 是失联路径：代次已被别人推进，<b>不允许再刷库</b>
 * （刷了也可能覆盖新主的数据）；实现应当丢弃未落库的改动并释放资源。
 *
 * <p><b>并发</b>：{@link #handle} 由宿主投递到该组的 Actor 上串行执行；
 * 生命周期回调由宿主线程调用，且与 {@code handle} 不重叠（宿主先停接客再回调）。
 */
public interface WarZoneUnit {

    /** 装载。允许抛异常：抛了说明这个组装不起来，宿主必须拒绝接活而不是带病运行。 */
    void onLoad();

    /** 进入收尾：不再接受新的对局/写入。 */
    void onDraining();

    /** 刷库（正常交接与关服前）。抛异常表示没刷成，宿主不得上报 FLUSHED。 */
    void onFlushBeforeHandoff();

    /** 释放资源。 */
    void onUnload();

    /**
     * 失联自裁：代次已被推进，<b>停止一切写入</b>。
     *
     * <p>默认实现不再刷库、直接释放；需要特殊清理（关闭文件、取消订阅）的实现覆写它。
     */
    default void onFenced() {
        onUnload();
    }

    /**
     * 处理一次业务操作。
     *
     * @param operation 操作名（与 {@code @PeerContract} 生成规则一致）
     * @param payload   负载
     * @return 应答负载（可为空数组）
     */
    byte[] handle(String operation, byte[] payload);

    /**
     * 该操作投递到哪个 Actor 上执行。
     *
     * <p>默认按「逻辑战区」串行（同一组的请求互斥，不同组完全并行）。热点场景
     * （全服唯一权威核心服只有一个组）应覆写成按业务实体拆桶，例如
     * {@code ActorKey.of(purpose(), "auction", auctionId)}；只有全局汇总操作留在组级 Actor 上。
     *
     * @param shardActor 宿主给的组级 Actor（默认返回值）
     */
    default ActorKey routeActorKey(ActorKey shardActor, String operation, byte[] payload) {
        return shardActor;
    }
}
