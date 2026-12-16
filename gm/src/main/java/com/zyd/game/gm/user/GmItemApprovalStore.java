package com.zyd.game.gm.user;

import java.util.List;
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

    /**
     * 取仍待审批的证据：该命令的最新一条是 {@code PENDING}，且还没有任何最终决定。
     *
     * <p>审批队列读它。最旧的在前（先来的先审）。
     *
     * @param limit 最多取几行
     * @return 待审批证据
     */
    List<GmItemApproval> findPending(int limit);

    /**
     * 一次写入多条最终决定（批量审批）。
     *
     * <p><b>全或无</b>：实现必须在一个事务里插完，任何一条失败（含唯一键冲突）整批回滚。
     * 部分写入会让「批量批准」变成「批准了一半还报告成功」。
     *
     * @param approvals 最终决定行（非空、每行都是最终决定）
     * @throws IllegalStateException 任一行冲突（如该命令已有最终决定）
     */
    void insertFinalAll(List<GmItemApproval> approvals);
}
