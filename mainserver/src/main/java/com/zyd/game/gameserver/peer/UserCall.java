package com.zyd.game.gameserver.peer;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * <b>「对某个玩家的一次调用」</b>：业务告诉投递器「调哪个操作、怎么编解码、本地怎么做、怎么读应答」，
 * 投递器负责「先问本地 → 按路由逐个问对端 → 汇总结论」（见 {@link UserCallDispatcher#call(long, UserCall)}）。
 *
 * <h2>业务接入一个新操作要做的事</h2>
 * <ol>
 *   <li>在 {@code server-rpc} 定义契约方法与它的 {@link PeerMethodCodec}（两端共用同一份线格式）；</li>
 *   <li>在目标进程登记入站处理器（{@code PeerOperations.registerContract}），处理器自己回答
 *       「这个玩家在不在本进程」，不在时返回<b>表示「不在这里」的应答</b>而不是抛异常；</li>
 *   <li>实现本接口：{@link #operation()} 与 {@link #codec()} 指向第 1 步的产物，
 *       {@link #callLocally(long)} 调用第 2 步登记的本地动作，{@link #completed(Object)} 与
 *       {@link #userNotHere(Object)} 告诉投递器怎么读应答；</li>
 *   <li>把实例交给 {@link UserCallRuntime#current()} 里的投递器：
 *       {@code UserCallRuntime.current().orElseThrow().call(userId, myCall)}。</li>
 * </ol>
 *
 * <h2>三条口径</h2>
 * <ul>
 *   <li><b>应答必须能分成三类</b>：完成了（停止询问）、这个进程没有这个玩家（继续问下一个）、
 *       其它（结果未知，既不算完成也不算「不在线」）。{@link #completed(Object)} 与 {@link #userNotHere(Object)}
 *       对同一个应答不要同时返回 {@code true}；两者都不是的应答按「没拿到确定结论」处理。</li>
 *   <li><b>{@link #requestId()} 是幂等键</b>：重试必须复用同一个值，不同的请求内容必须用不同的值
 *       （接收方按它去重，并比对请求内容）。</li>
 *   <li><b>{@link #callLocally(long)} 抛异常表示「本地没给出结论」</b>，投递器会继续问对端；
 *       「玩家不在本进程」是正常结论，要用「不在这里」的应答表达，不要抛。</li>
 * </ul>
 *
 * <p><b>并发</b>：实现应当无状态或线程安全（会被不同线程并发调用）。每次 {@code call} 只使用一个实例。
 *
 * @param <REP> 应答类型（由 {@link PeerMethodCodec#decodeReply} 解出）
 */
public interface UserCall<REP> {

    /** 操作名：契约前缀 + 方法名，必须与目标进程登记入站处理器时用的一致。 */
    String operation();

    /** 这个操作的编解码；调用方用它编码请求、解码应答。 */
    PeerMethodCodec codec();

    /** 幂等键（不能为空；重试复用同一个值，不同内容换一个新值）。 */
    String requestId();

    /**
     * 契约方法的参数：交给 {@link PeerMethodCodec#encodeRequest(Object[])}。
     *
     * @param userId 目标玩家（由投递器按路由传入）
     */
    Object[] arguments(long userId);

    /**
     * 在本进程执行。玩家不在本进程时返回「不在这里」的应答（{@link #userNotHere(Object)} 为 {@code true}）；
     * 本地故障直接抛 {@link RuntimeException}（投递器会把它记为「没给出结论」并继续问对端）。
     */
    REP callLocally(long userId);

    /** 这个进程完成了这次调用：投递器停止询问后面的候选。 */
    boolean completed(REP reply);

    /** 这个进程没有该玩家：投递器继续问下一个候选。 */
    boolean userNotHere(REP reply);

    /** 应答的简短描述（写进失败明细与日志）；默认用 {@link Object#toString()}。 */
    default String describe(REP reply) {
        return String.valueOf(reply);
    }
}
