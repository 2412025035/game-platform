package com.zyd.game.windowbench.load;

import com.zyd.game.windowbench.BenchPlan;

import java.util.concurrent.CompletableFuture;

/**
 * 负载来源（SPI）：把"这次基准压什么"与"怎么测"分开。
 * <p>
 * 两种形态由 {@link #ownsBody()} 区分，它们能提供的指标不同 —— 这个区别决定了窗口结论是否可信：
 * <ul>
 *   <li><b>框架驱动消息体</b>（{@link SyntheticLoad}，{@code ownsBody()=true}）：
 *       消息体是基准自己写的，可以在体内埋点，于是能<b>分开</b>拿到
 *       {@link #serviceNanos(int) 服务时长}与 {@link #queueNanos(int) 排队等待}。
 *       服务时长是 Little's Law 的输入，排队等待是"窗口够不够"的直接证据；</li>
 *   <li><b>真实业务负载</b>（用户适配器，{@code ownsBody()=false}）：消息体在业务模块的 actor 内执行，
 *       基准无法在中间埋点，只能测到<b>端到端</b>（提交 → future 完成）。
 *       此时服务与排队混在一起，所以 {@code calibrate} 不会拿端到端当服务时长 ——
 *       那会把排队时间再算一遍，把窗口配大。</li>
 * </ul>
 * 实现类会收到并发调用（多条消息同时提交），需要自己保证线程安全。
 */
public interface LoadSource {

    /**
     * 一次性准备：注册模块、预热连接池等。灌负载之前调用且只调用一次。
     * <p>
     * 真实业务适配器通常在这里调用对应模块的 {@code bootstrap()}（模块登记幂等），
     * 以及预热 DB/Redis 连接，避免把"第一次建连"算进服务时长。
     */
    void prepare(BenchPlan plan) throws Exception;

    /**
     * 提交第 {@code index} 条消息，返回"该消息完成"时完成的 future。
     * <p>
     * <b>返回 null 表示提交未被受理</b>（例如邮箱满被背压拒绝），该条记为 rejected 且不计延迟。
     * 抛异常视为基准自身故障，会中断本次运行并把异常暴露出来；
     * 业务失败不应该用异常表达，应在消息体内自行处理。
     *
     * @param index   消息序号（0 开始，用于生成可复现的负载）
     * @param actorId 该条归属的 actor 数字 id（由 {@code --actors} 与序号推导）
     */
    CompletableFuture<?> submit(int index, long actorId);

    /**
     * 是否由本次基准自己执行消息体。false 时报告不输出服务时长，且不用于窗口换算。
     */
    default boolean ownsBody() {
        return false;
    }

    /**
     * 第 {@code index} 条消息的<b>服务时长</b>（纳秒，消息体自身耗时）；不适用时返回 0。
     * <p>
     * 只有 {@link #ownsBody()} 为 true 的实现才应该返回有效值。
     */
    default long serviceNanos(int index) {
        return 0L;
    }

    /**
     * 第 {@code index} 条消息的<b>排队等待</b>（纳秒，提交 → 消息体开始）；不适用时返回 0。
     */
    default long queueNanos(int index) {
        return 0L;
    }
}
