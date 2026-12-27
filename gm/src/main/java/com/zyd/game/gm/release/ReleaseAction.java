package com.zyd.game.gm.release;

/**
 * 推动发布状态机前进 / 停止 / 回退的动作（M3 §3）。
 *
 * <p>与状态一一对应：每个动作只在一部分状态下合法，由 {@link ReleaseStateMachine} 校验。
 */
public enum ReleaseAction {

    /** PREPARE → CANARY：开始灰度首档。 */
    START_CANARY,
    /** CANARY → STEP 或 STEP → STEP：进入下一档扩量（5% → 25% → 50%）。 */
    STEP,
    /** STEP（最后一档）→ PROMOTE：全量切到新组。 */
    PROMOTE,
    /** PROMOTE → DONE：观察窗结束，发布完成。 */
    COMPLETE,
    /** CANARY / STEP / PROMOTE → ABORT：停止扩量（不自动回滚）。 */
    ABORT,
    /** PREPARE / CANARY / STEP / PROMOTE / ABORT → ROLLBACK：按逆序指回旧组。 */
    ROLLBACK
}
