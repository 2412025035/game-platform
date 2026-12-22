package com.zyd.game.gm.user;

import java.util.List;
import java.util.Optional;

/**
 * <b>管理库不可用时的占位存储</b>：每个方法都抛 {@link UserItemUnavailableException}。
 *
 * <p><b>为什么不是「内存里先记着」</b>：受理意图是「这笔资产变更已授权」的唯一证据。
 * 记在内存里，进程一重启就消失，而操作员看到的却是「已受理」—— 那正是设计文档 §3.1
 * 明令禁止的「实际改了但无法追溯」的镜像：这里会变成「声称受理、其实没有」。
 *
 * <p><b>为什么不让 GM 启动失败</b>：没有管理库时 GM 的查询、踢人等能力仍然可用；
 * 拒绝启动是过度反应。这里的失败方向是「发放入口明确回 503」，而不是「静默放行」。
 *
 * <p><b>并发</b>：无状态，可跨线程共享。
 */
final class UnavailableGmItemCommandStore implements GmItemCommandStore {

    private static final String MESSAGE = "本进程没有可用的管理库（gm.audit.jdbc.url 缺失，或 "
            + "db/schema/13-platform_gm.schema.sql 里的 gm_item_command 没建）：受理意图无处落盘，不允许发放 —— "
            + "发出去的东西必须能追溯";

    @Override
    public Optional<GmItemCommand> find(String commandId) {
        throw new UserItemUnavailableException(UserItemUnavailableException.REASON_STORE_NOT_CONFIGURED,
                MESSAGE, null);
    }

    @Override
    public void insert(GmItemCommand command) {
        throw new UserItemUnavailableException(UserItemUnavailableException.REASON_STORE_NOT_CONFIGURED,
                MESSAGE, null);
    }

    @Override
    public boolean confirmPreview(String commandId, String previewDigest, long nowMs) {
        throw new UserItemUnavailableException(UserItemUnavailableException.REASON_STORE_NOT_CONFIGURED,
                MESSAGE, null);
    }

    @Override
    public boolean expirePreview(String commandId, long nowMs) {
        throw new UserItemUnavailableException(UserItemUnavailableException.REASON_STORE_NOT_CONFIGURED,
                MESSAGE, null);
    }

    @Override
    public boolean claimForDispatch(String commandId, long nowMs, long leaseMs) {
        throw new UserItemUnavailableException(UserItemUnavailableException.REASON_STORE_NOT_CONFIGURED,
                MESSAGE, null);
    }

    @Override
    public void finish(String commandId, GmItemCommandStatus status, String resultCode, String resultDetail,
                       long nowMs) {
        throw new UserItemUnavailableException(UserItemUnavailableException.REASON_STORE_NOT_CONFIGURED,
                MESSAGE, null);
    }

    @Override
    public List<GmItemCommand> findUnfinished(int limit) {
        throw new UserItemUnavailableException(UserItemUnavailableException.REASON_STORE_NOT_CONFIGURED,
                MESSAGE, null);
    }
}
