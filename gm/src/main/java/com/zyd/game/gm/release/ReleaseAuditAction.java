package com.zyd.game.gm.release;

/**
 * 发布审计流水的动作（对应 M3 §4.1 {@code release_audit.action}）。
 *
 * <p>既能从流水还原每次状态跃迁（*_STAGE 类动作，{@code unitOrShard="*"}），
 * 也能还原每个单元/分片的切换与回滚（{@code unit:12} / {@code shard:p/s/g}）。
 */
public enum ReleaseAuditAction {

    /** 创建发布（进入 PREPARE）。 */
    CREATE,
    /** PREPARE 期间登记目标单元/分片清单。 */
    REGISTER_TARGETS,
    /** 进入 CANARY 首档（汇总行 + 每个新切目标的明细行）。 */
    START_CANARY,
    /** 进入下一档扩量（汇总行 + 每个新切目标的明细行）。 */
    STEP,
    /** 全量切到新组（汇总行 + 每个新切目标的明细行）。 */
    PROMOTE,
    /** 观察窗结束，发布完成。 */
    COMPLETE,
    /** 停止扩量（不自动回滚）。 */
    ABORT,
    /** 逆序指回旧组（汇总行 + 每个回滚目标的明细行）。 */
    ROLLBACK,
    /** 紧急强切：跳过常规排空时序，需二次确认 + 必填原因。 */
    FORCE_HANDOFF
}
