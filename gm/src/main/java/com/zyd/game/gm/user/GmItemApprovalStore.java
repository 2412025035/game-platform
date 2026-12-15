package com.zyd.game.gm.user;

import java.util.Optional;

/**
 * <b>审批证据的持久化</b>（{@code platform_gm.gm_item_approval}）。
 *
 * <p>与 {@link GmItemCommandStore} 分工：命令存储回答「推进到哪」，审批存储回答
 * 「谁在哪个载荷上批过」。派发门禁两者都要读。
 *
 * <p><b>并发</b>：实现必须线程安全；最终决定的写入依靠
 * {@code Uk_FinalCommand} 唯一键，两个审批人同时批准只有一个成功。
 */
public interface GmItemApprovalStore {

    /**
     * 写一条待审批证据。
     *
     * @param approval 必须是 {@link GmItemApproval.Decision#PENDING}
     * @return 写入后的行（带自增 id）
     */
    GmItemApproval insertPending(GmItemApproval approval);

    /**
     * 写一条最终决定。
     *
     * @param approval 必须是最终决定
     * @throws IllegalStateException 该命令已有最终决定（唯一键冲突）
     */
    void insertFinal(GmItemApproval approval);

    /**
     * 读一条命令最近的一条审批证据（按 {@code ApprovalId} 倒序）。
     *
     * <p>派发门禁用它一次拿到三种事实：没有任何行 = 受理时不需要审批；
     * 最新是 {@code PENDING} = 等审批；最新是最终决定 = 按决定与摘要判定。
     *
     * @param commandId 命令身份
     * @return 最近一条；从未写过审批时为空
     */
    Optional<GmItemApproval> findLatest(String commandId);
}
