package com.zyd.game.gm.release;

/**
 * 非法状态跃迁：当前状态不允许该动作（例如 PREPARE 直接 PROMOTE、DONE 之后再 ROLLBACK）。
 */
public final class ReleaseTransitionException extends RuntimeException {

    private final ReleaseState from;

    private final ReleaseAction action;

    public ReleaseTransitionException(ReleaseState from, ReleaseAction action) {
        super("非法状态跃迁：" + from + " 不允许动作 " + action);
        this.from = from;
        this.action = action;
    }

    public ReleaseState from() {
        return from;
    }

    public ReleaseAction action() {
        return action;
    }
}
