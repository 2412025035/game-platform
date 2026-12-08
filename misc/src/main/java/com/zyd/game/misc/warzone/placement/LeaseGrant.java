package com.zyd.game.misc.warzone.placement;

import java.util.Objects;

/**
 * 一次续租 / 申请的结论：租约本身 + 是否授予 + 该执行的指令。
 *
 * @param lease     当前租约（未授予时也带回来，便于节点知道自己落后到第几代）
 * @param granted   是否授予（或继续持有）
 * @param directive 下一步动作（见 {@link LeaseDirective}）
 * @param reason    人可读原因（未授予时必填，供排查）
 */
public record LeaseGrant(ShardLease lease, boolean granted, LeaseDirective directive, String reason) {

    public LeaseGrant {
        Objects.requireNonNull(lease, "lease");
        Objects.requireNonNull(directive, "directive");
        Objects.requireNonNull(reason, "reason");
    }

    public static LeaseGrant granted(ShardLease lease) {
        return new LeaseGrant(lease, true, LeaseDirective.NONE, "ok");
    }

    public static LeaseGrant rejected(ShardLease lease, LeaseDirective directive, String reason) {
        return new LeaseGrant(lease, false, directive, reason);
    }
}
