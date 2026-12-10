package com.zyd.game.actor.pool;

import java.util.Objects;

/**
 * 一个 lane 的<b>语义</b>：关闭时消息默认可不可丢、是否在提交期拒绝可丢消息。
 * <p>
 * 与 lane 的<b>容量</b>（窗口、时间片、邮箱容量）明确分开：容量走配置
 * （{@code <Lane window="...">}），语义只跟着代码走。这样运维能把窗口调大调小，
 * 但<b>不能</b>把关键类型挪进可丢 lane —— 后者是语义破坏，不是调参。
 *
 * <h2>为什么语义必须是代码常量而不是配置属性</h2>
 * 若 {@code discardOnShutdown="true"} 能写在 XML 里，一次误改就会让关键消息被静默丢弃，
 * 而现象是「压测/停机时少了几条」，从日志上看不出来。语义写成代码常量后，改动必须过代码评审。
 *
 * <h2>三个内置策略</h2>
 * <ul>
 *   <li>{@link #critical()}：默认必消费，且<b>提交期拒绝</b>显式声明可丢的消息；</li>
 *   <li>{@link #normal()}：默认可消费，可丢性由每条消息自己声明；</li>
 *   <li>{@link #bestEffort()}：默认可丢（压测驱动、统计采样这类丢了能重建的消息）。</li>
 * </ul>
 *
 * <h2>追加自定义 lane 时怎么选</h2>
 * 只有「同一批消息的丢弃语义一致、且需要与既有 lane 在窗口上隔离」才值得新开一个 lane。
 * 仅仅想调容量就用 {@code <Type cap>} 或 lane 的窗口，不要新增 lane ——
 * 每多一个 lane 就多一套调度器与一套内存，成本随 lane 数线性上升。
 * 新 lane 的语义用 {@link #of(ActorShutdownDisposition, boolean)} 显式写出，不要隐式取默认。
 *
 * <p><b>并发</b>：不可变 record，可跨线程共享。
 */
public record LanePolicy(
        ActorShutdownDisposition defaultShutdownDisposition,
        boolean rejectsDiscardOnShutdown
) {

    public LanePolicy {
        Objects.requireNonNull(defaultShutdownDisposition, "defaultShutdownDisposition 不能为 null");
        if (rejectsDiscardOnShutdown
                && defaultShutdownDisposition == ActorShutdownDisposition.DISCARD_ON_SHUTDOWN) {
            // 自相矛盾：默认就可丢，却又拒绝显式可丢 —— 那个 lane 会无法提交任何可丢消息。
            throw new IllegalArgumentException(
                    "rejectsDiscardOnShutdown 与 defaultShutdownDisposition=DISCARD_ON_SHUTDOWN 互相矛盾："
                            + "默认就可丢的 lane 不能再拒绝可丢消息");
        }
    }

    /**
     * 关键路径：默认必消费，并在提交期拒绝显式可丢的消息。
     * <p>
     * 为什么要在提交期拒绝而不是悄悄升级成必消费：悄悄升级会让调用点以为它写的可丢语义生效了，
     * 而实际行为不同 —— 属于静默改写语义（见 {@code ActorRuntime#requireDispositionAllowed}）。
     */
    public static LanePolicy critical() {
        return new LanePolicy(ActorShutdownDisposition.MUST_CONSUME, true);
    }

    /** 常规业务：默认必消费，可丢性交给每条消息自己声明。 */
    public static LanePolicy normal() {
        return new LanePolicy(ActorShutdownDisposition.MUST_CONSUME, false);
    }

    /** 可丢 / 可重建：默认丢弃，不值得占 CPU。 */
    public static LanePolicy bestEffort() {
        return new LanePolicy(ActorShutdownDisposition.DISCARD_ON_SHUTDOWN, false);
    }

    /**
     * 自定义策略的唯一入口。两个参数都必须显式给出，避免「没写就取默认」。
     *
     * @param defaultShutdownDisposition 该 lane 下消息的默认关闭语义
     * @param rejectsDiscardOnShutdown   是否在提交期拒绝显式声明可丢的消息
     */
    public static LanePolicy of(ActorShutdownDisposition defaultShutdownDisposition,
                                boolean rejectsDiscardOnShutdown) {
        return new LanePolicy(defaultShutdownDisposition, rejectsDiscardOnShutdown);
    }
}
