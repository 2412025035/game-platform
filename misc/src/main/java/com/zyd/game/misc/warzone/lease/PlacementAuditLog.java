package com.zyd.game.misc.warzone.lease;

/**
 * 合服单元归属迁移审计日志（只追加）。
 */
public interface PlacementAuditLog {

    /**
     * 追加一条审计流水；写失败抛 {@link RuntimeException}（不能让无审计的迁移静默成功）。
     */
    void append(PlacementAuditEntry entry);
}
