package com.zyd.game.gm.user;

import java.util.List;
import java.util.Optional;

/**
 * <b>GM 物品发放命令的持久化</b>（{@code platform_gm.gm_item_command}）。
 *
 * <p>它是「受理意图与推进状态」的唯一出处：{@link GmItemGrantService} 在<b>派发之前</b>
 * 先写意图，之后每一步都通过本接口落库。没有它就不允许派发 —— 管理库不可用时
 * 发出去的东西无法追溯（设计文档 §3.1）。
 *
 * <h2>为什么把「领取派发权」做成一个单独的方法</h2>
 * 两个操作员同时点「重试」时，若各自先读状态再派发，两边都会看到 {@code ACCEPTED}
 * 并各发一次。{@link #claimForDispatch} 是一条带条件的单语句 UPDATE：
 * 只有把状态从「可派发」改成 {@code PROCESSING} 的那一方拿到 {@code true}。
 * 这不构成「只执行一次」的保证（租约过期后可以被重新领取），最终防重复仍然靠游戏服
 * 按 {@code commandId} 判重。
 *
 * <p><b>并发</b>：实现必须线程安全（GM 是多线程的 Web 应用）；单条语句、不加显式事务。
 */
public interface GmItemCommandStore {

    /**
     * 按命令身份读一行。
     *
     * @param commandId 命令身份
     * @return 命令；不存在时为空
     */
    Optional<GmItemCommand> find(String commandId);

    /**
     * 写入一条新受理的命令（状态 {@code ACCEPTED}）。
     *
     * @throws RuntimeException 主键冲突（同一个 {@code commandId} 被受理两次 = 调用方缺陷）
     */
    void insert(GmItemCommand command);

    /**
     * 领取派发权：把「可派发」改成 {@code PROCESSING}，派发次数 +1。
     *
     * <p>可领取的状态：{@code ACCEPTED}、{@code UNKNOWN}，以及租约已过期的 {@code PROCESSING}
     * （上一次派发的进程可能已经死了）。租约过期<b>不证明</b>旧执行者已停 ——
     * 所以重试仍然带同一个 {@code commandId}，由游戏服判重。
     *
     * @param commandId 命令身份
     * @param nowMs     当前时刻
     * @param leaseMs   租约时长（{@code PROCESSING} 超过它可被重新领取）
     * @return {@code true} = 本次领取成功，可以派发；{@code false} = 别人在推进 / 已定案
     */
    boolean claimForDispatch(String commandId, long nowMs, long leaseMs);

    /**
     * 写结果。
     *
     * @param status       目标状态；终态时同时写 {@code FinishedAtMs}
     * @param resultCode   业务结论码（可空）
     * @param resultDetail 人读说明（可空，超长由 {@link GmItemCommand} 截断）
     * @param nowMs        当前时刻
     */
    void finish(String commandId, GmItemCommandStatus status, String resultCode, String resultDetail,
                long nowMs);

    /**
     * 取尚未定案的命令（{@code ACCEPTED} / {@code PROCESSING} / {@code UNKNOWN}），最旧的在前。
     *
     * <p>启动恢复与「有没有卡住的命令」都读它。{@code PROCESSING} 也在内：它可能是
     * 上一个进程崩溃时留下的，租约过期后可以被重新领取。
     *
     * @param limit 最多取几行
     * @return 命令列表
     */
    List<GmItemCommand> findUnfinished(int limit);
}
