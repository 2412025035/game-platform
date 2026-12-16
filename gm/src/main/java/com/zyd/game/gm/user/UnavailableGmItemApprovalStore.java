package com.zyd.game.gm.user;

import java.util.List;
import java.util.Optional;

/**
 * <b>管理库不可用时的审批占位存储</b>：每个方法都抛 {@link UserItemUnavailableException}。
 *
 * <p>与 {@link UnavailableGmItemCommandStore} 同一取向：审批证据落不了盘就不允许推进，
 * 失败方向是「明确回 503」，不是「当作已批准」。
 */
final class UnavailableGmItemApprovalStore implements GmItemApprovalStore {

    static final String MESSAGE = "本进程没有可用的管理库：审批规则与审批证据无处读写，"
            + "物品写操作不可用（gm.audit.jdbc.url 缺失，或 13-platform_gm.schema.sql 里的审批表没建）";

    static UserItemUnavailableException unavailable() {
        return new UserItemUnavailableException(UserItemUnavailableException.REASON_STORE_NOT_CONFIGURED,
                MESSAGE, null);
    }

    @Override
    public GmItemApproval insertPending(GmItemApproval approval) {
        throw unavailable();
    }

    @Override
    public void insertFinal(GmItemApproval approval) {
        throw unavailable();
    }

    @Override
    public Optional<GmItemApproval> findLatest(String commandId) {
        throw unavailable();
    }

    @Override
    public List<GmItemApproval> findPending(int limit) {
        throw unavailable();
    }

    @Override
    public void insertFinalAll(List<GmItemApproval> approvals) {
        throw unavailable();
    }
}
