package com.zyd.game.misc.warzone.lease;

/**
 * 合服单元归属迁移审计流水式（M1 §6：每次状态迁移写审计流水）。
 *
 * @param atMs            发生时刻
 * @param unitId          单元 id
 * @param action          BEGIN_DRAIN / COMPLETE_HANDOFF / ROLLBACK / FORCE_HANDOFF / IMPORT_STATIC
 * @param fromState       迁移前状态（例如 ACTIVE / FLUSHED / NONE）
 * @param toState         迁移后状态（例如 DRAINING / ACTIVE）
 * @param fromOwnerNodeId 迁移前 owner
 * @param toOwnerNodeId   迁移后 owner
 * @param fromOwnerEpoch  迁移前代次
 * @param toOwnerEpoch    迁移后代次
 * @param operator        操作者
 * @param reason          原因
 * @param source          入口（control-plane / cli / test）
 */
public record PlacementAuditEntry(long atMs, int unitId, String action, String fromState, String toState,
                                  int fromOwnerNodeId, int toOwnerNodeId, long fromOwnerEpoch,
                                  long toOwnerEpoch, String operator, String reason, String source) {

    public PlacementAuditEntry {
        action = action == null ? "" : action;
        fromState = fromState == null ? "" : fromState;
        toState = toState == null ? "" : toState;
        operator = operator == null ? "" : operator.trim();
        reason = reason == null ? "" : reason.trim();
        source = source == null || source.isBlank() ? "control-plane" : source.trim();
    }
}
