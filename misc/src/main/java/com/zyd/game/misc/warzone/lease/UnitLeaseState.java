package com.zyd.game.misc.warzone.lease;

/**
 * 合服单元租约状态（{@code game_unit_lease.State}，M1 §4.1）。
 *
 * <pre>
 * ACTIVE ──(控制面 begin-drain)──► DRAINING ──(旧主刷完上报)──► FLUSHED ──(控制面 complete-handoff)──► ACTIVE(新主, epoch+1)
 * </pre>
 */
public enum UnitLeaseState {

    /** 当前 owner 正常服务。 */
    ACTIVE,
    /** 控制面已要求排空：旧主踢人/等走完/刷库，期间拒绝新写。 */
    DRAINING,
    /** 旧主已刷完并上报，等待控制面把 owner 切走并推进 epoch。 */
    FLUSHED,
    /** 旧主已本地自裁（失权），不能按正常切主完成，需确认后 force-handoff。 */
    FENCED;

    /** 从库里的字符串解析状态；未知值直接报错（控制面不允许写坏行）。 */
    public static UnitLeaseState parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("State 为空");
        }
        try {
            return UnitLeaseState.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("未知的 game_unit_lease.State：" + raw);
        }
    }
}
