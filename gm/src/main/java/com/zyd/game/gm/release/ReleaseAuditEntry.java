package com.zyd.game.gm.release;

/**
 * 一条发布审计流水（M3 §4.1 {@code release_audit} 的同构记录）。
 *
 * @param atMs        发生时刻（毫秒）
 * @param releaseId   所属发布 id
 * @param action      动作
 * @param unitOrShard 目标：{@code *} 汇总行 / {@code unit:<id>} / {@code shard:<key>}
 * @param fromOwner   切换前归属组（旧组或新组）
 * @param toOwner     切换后归属组
 * @param fromEpoch   切换前逻辑代次
 * @param toEpoch     切换后逻辑代次（每次切换/回滚 +1）
 * @param operator    操作员（来自认证会话；自动动作为 {@code system}）
 * @param reason      操作原因
 */
public record ReleaseAuditEntry(long atMs, long releaseId, String action, String unitOrShard,
                                String fromOwner, String toOwner, long fromEpoch, long toEpoch,
                                String operator, String reason) {

    public ReleaseAuditEntry {
        action = action == null ? "" : action;
        unitOrShard = unitOrShard == null || unitOrShard.isBlank() ? "*" : unitOrShard.trim();
        fromOwner = fromOwner == null ? "" : fromOwner;
        toOwner = toOwner == null ? "" : toOwner;
        operator = operator == null ? "" : operator;
        reason = reason == null ? "" : reason;
    }
}
