package com.zyd.game.gm.release;

/**
 * 服务端统一发布状态机（M3 §3）的状态集合。
 *
 * <pre>
 * PREPARE ──► CANARY ──► STEP(5%→25%→50%) ──► PROMOTE ──► DONE
 *    │          │              │                  │
 *    │          └──► ABORT ◄───┴──────────────────┘
 *    │                 │  （熔断 / 人工停扩量）
 *    └──► ROLLBACK ◄────┘  （按已发布单元逆序切回旧组）
 * </pre>
 */
public enum ReleaseState {

    /** 新进程组已启动，登记目标单元/分片并等待进入灰度。 */
    PREPARE,
    /** 灰度首档：取前 1–2 个目标切到新组（设计口径：1 内部服 + 1 小服）。 */
    CANARY,
    /** 按档位扩量：5% → 25% → 50%，每档重新评估。 */
    STEP,
    /** 全量目标已切到新组，旧组保持待命观察。 */
    PROMOTE,
    /** 发布完成；旧组进入可下线窗口（终态）。 */
    DONE,
    /** 停止扩量但尚未回滚，等待人工确认后再决定是否回滚。 */
    ABORT,
    /** 已按逆序把已切目标指回旧组（终态）。 */
    ROLLBACK;

    /** 终态：不再接受任何状态迁移。 */
    public boolean terminal() {
        return this == DONE || this == ROLLBACK;
    }
}
