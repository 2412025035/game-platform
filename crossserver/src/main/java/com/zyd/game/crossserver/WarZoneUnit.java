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
     * 静默：等<b>本组所有已受理的业务</b>执行完（交接前必调，框架在调用它之前已经等过组级 Actor）。
     *
     * <p><b>默认实现是空的，因为它默认成立</b>：框架把每个请求投到该组的 shard Actor 上并
     * {@code join}，交接时先 fence 再往同一个 Actor 排一个屏障任务并等它完成 ——
     * 屏障之前的消息都已执行完。所以只要你没有覆写 {@link #routeActorKey}，这里无事可做。
     *
     * <p><b>覆写了 {@link #routeActorKey}（按业务实体拆桶）就必须覆写本方法</b>：
     * 框架只知道组级 Actor，不知道你另外拆了哪些桶。实现要阻塞到「这些桶里已受理的消息都执行完」
     * （例如对每个桶投一个空任务并等它完成）。不覆写的后果是：交接刷库时那些桶里还有在跑的写，
     * 刷库看到的不是最终状态，新主接管后这部分数据<b>永久丢失</b>。
     *
     * <p><b>调用时机</b>：{@code fence → onDraining() → quiesce() → onFlushBeforeHandoff()}，
     * 且只会在这台机器确实不再是这一组的主时发生。实现不要在这里启动新的业务写入。
     */
    default void quiesce() {
    }

    /**
     * 交接对账摘要：把「我这份状态」压成一个字符串（计数/版本号/余额校验和的组合）。
     *
     * <p><b>为什么需要它</b>：框架能保证「旧主刷库一定发生在停止受理之后」（顺序 + 屏障），
     * 但保证不了「业务真的把该写的都写了」。摘要让<b>新主</b>在接手前验证自己看到的状态与旧主
     * 刷库的结果一致 —— 这是唯一能发现「业务 flush 写漏了某张表」的机制。
     *
     * <p><b>默认返回空串 = 不支持对账</b>：不支持时退化为「只靠顺序保证」，框架不会因此拒绝接手。
     * 是否实现取决于这份状态能不能算出稳定摘要；能算的（余额、进度、排行榜快照）建议都实现。
     *
     * <p><b>调用时机</b>：{@code onFlushBeforeHandoff()} 之后立刻调用（此时状态就是刚落库的那份）。
     * 实现必须是<b>纯读、非阻塞</b>：它在交接路径上，不能去查库或发 RPC。
     *
     * @return 稳定摘要（同一份状态多次调用得到同一值）；空串 = 不参与对账
     */
    default String stateDigest() {
        return "";
    }

    /**
     * 交接对账：拿旧主留下的摘要校验自己手里的状态。
     *
     * <p><b>调用时机</b>：新主 {@code onLoad()} 之后、<b>注册单元之前</b>。返回 false 时框架不会
     * 让这一组接客（路由回 {@code NOT_OWNER}），并请求控制面<b>退回给交接前的持有者</b>
     * （代次再 +1）—— 数据在旧主那边是已刷库且自洽的，退回去比带着可疑数据服务正确。
     *
     * <p><b>默认实现返回 true</b>：旧主没给摘要（{@code stateDigest()} 为空）时框架也不会调用它；
     * 覆写了 {@link #stateDigest()} 的玩法建议同时覆写本方法。
     *
     * @param previousDigest 旧主刷库完成时留下的摘要（不会为空）
     * @return true = 一致，可以接客
     */
    default boolean onVerifyHandoff(String previousDigest) {
        return true;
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
