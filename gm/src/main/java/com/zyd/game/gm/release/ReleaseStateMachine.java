package com.zyd.game.gm.release;

import java.util.Objects;

/**
 * 统一发布状态机的纯迁移规则（M3 §3，确定性、无 I/O）。
 *
 * <p><b>为什么单独抽成纯函数</b>：状态机是发布安全的核心约束，必须能脱离存储与 HTTP 做穷举测试；
 * 持久化与审计由 {@link ReleaseService} / {@link FileReleaseStore} 负责。
 *
 * <p><b>档位</b>：{@code stepIndex} 0 = 未开始扩量（PREPARE/CANARY），
 * 1/2/3 = STEP 的 5%/25%/50%，4 = PROMOTE/DONE 的 100%。
 */
public final class ReleaseStateMachine {

    /** 档位对应的目标占比（下标 0 对应 stepIndex 1；stepIndex 4 = 全量）。 */
    private static final int[] STEP_PERCENTAGES = {5, 25, 50, 100};

    /** 最后一档扩量的 stepIndex（50%）；再前进就是 PROMOTE。 */
    public static final int LAST_STEP_INDEX = 3;

    /** PROMOTE 对应的 stepIndex（100%）。 */
    public static final int PROMOTE_STEP_INDEX = 4;

    /** CANARY 首档最多切多少个目标（口径：1 内部服 + 1 小服）。 */
    public static final int CANARY_TARGET_LIMIT = 2;

    private ReleaseStateMachine() {
    }

    /**
     * 计算动作后的目标状态。
     *
     * @throws ReleaseTransitionException 当前状态不允许该动作
     */
    public static ReleaseState next(ReleaseState from, ReleaseAction action) {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(action, "action");
        return switch (action) {
            case START_CANARY -> {
                if (from == ReleaseState.PREPARE) {
                    yield ReleaseState.CANARY;
                }
                throw new ReleaseTransitionException(from, action);
            }
            case STEP -> {
                if (from == ReleaseState.CANARY || from == ReleaseState.STEP) {
                    yield ReleaseState.STEP;
                }
                throw new ReleaseTransitionException(from, action);
            }
            case PROMOTE -> {
                if (from == ReleaseState.STEP) {
                    yield ReleaseState.PROMOTE;
                }
                throw new ReleaseTransitionException(from, action);
            }
            case COMPLETE -> {
                if (from == ReleaseState.PROMOTE) {
                    yield ReleaseState.DONE;
                }
                throw new ReleaseTransitionException(from, action);
            }
            case ABORT -> {
                if (from == ReleaseState.CANARY || from == ReleaseState.STEP
                        || from == ReleaseState.PROMOTE) {
                    yield ReleaseState.ABORT;
                }
                throw new ReleaseTransitionException(from, action);
            }
            case ROLLBACK -> {
                if (from == ReleaseState.PREPARE || from == ReleaseState.CANARY || from == ReleaseState.STEP
                        || from == ReleaseState.PROMOTE || from == ReleaseState.ABORT) {
                    yield ReleaseState.ROLLBACK;
                }
                throw new ReleaseTransitionException(from, action);
            }
        };
    }

    /** 当前状态是否允许该动作（不抛异常版本，供视图列出可执行动作）。 */
    public static boolean allows(ReleaseState from, ReleaseAction action) {
        try {
            next(from, action);
            return true;
        } catch (ReleaseTransitionException e) {
            return false;
        }
    }

    /** stepIndex 对应的扩量占比：0 表示未开始，1..4 对应 5/25/50/100。 */
    public static int percentageForStep(int stepIndex) {
        if (stepIndex <= 0 || stepIndex > STEP_PERCENTAGES.length) {
            return 0;
        }
        return STEP_PERCENTAGES[stepIndex - 1];
    }

    /** 档位对应的目标数：ceil(total × percent%)，至少 1（当 total>0）且不超过 total。 */
    public static int targetCount(int total, int percent) {
        if (total <= 0 || percent <= 0) {
            return 0;
        }
        int count = (int) Math.ceil(total * (percent / 100.0));
        return Math.min(total, Math.max(1, count));
    }

    /** CANARY 首档目标数：min(total, 2)。 */
    public static int canaryCount(int total) {
        return Math.min(Math.max(total, 0), CANARY_TARGET_LIMIT);
    }
}
