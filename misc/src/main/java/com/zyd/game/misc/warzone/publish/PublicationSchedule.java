package com.zyd.game.misc.warzone.publish;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Objects;

/**
 * 周期发布的<b>时间口径</b>：周期边界、时区、提前量、准备截止 —— 纯计算，不读墙上时钟。
 *
 * <p><b>为什么把时间口径做成一个对象</b>：任务书 §8.4 的核心是「什么时候计算、什么时候发布、
 * 什么时候生效」三件事分开。这三件事全部由「周期从哪一刻开始」决定，而它一旦散在调度代码里，
 * 就会变成「在某个进程的默认时区里算」—— 于是测试机与生产机算出不同周期，
 * 而两边都「成功」。
 *
 * <p><b>时区必须显式传</b>：{@code ZoneOffset} 是构造参数，绝不读 {@code ZoneId.systemDefault()}。
 * 跨日边界（本地 00:00）是这类代码唯一真正难的部分，而它只有在时区固定时才可测。
 *
 * <p><b>为什么周期对齐到本地零点而不是「首次运行时」</b>：对齐到首次运行时刻会让周期边界
 * 随部署时间漂移，同一份配置在两台机器上算出不同周期键 —— 而周期键进摘要、进发布记录。
 *
 * <p><b>并发</b>：不可变，可跨线程共享。
 *
 * @param purpose     用途（配置数据，例如 {@code ranking}）
 * @param offset      周期对齐所用的时区偏移（显式传，不读系统默认）
 * @param periodDays  周期长度（天）：1 = 每日，7 = 每周；必须为正
 * @param leadTimeMs  提前量：在生效前多久允许发布（任务可在生效前重试）
 * @param prepareByMs 准备截止：生效前多久必须已经发布；超过它仍无版本要<b>告警</b>
 */
public record PublicationSchedule(String purpose, ZoneOffset offset, int periodDays, long leadTimeMs,
                                  long prepareByMs) {

    private static final long DAY_MS = 86_400_000L;

    public PublicationSchedule {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(offset, "offset");
        if (purpose.isBlank()) {
            throw new IllegalArgumentException("purpose 不能为空");
        }
        if (periodDays <= 0) {
            throw new IllegalArgumentException("periodDays 必须为正：" + periodDays);
        }
        if (leadTimeMs < 0) {
            throw new IllegalArgumentException("leadTimeMs 不能为负：" + leadTimeMs);
        }
        if (prepareByMs < 0) {
            throw new IllegalArgumentException("prepareByMs 不能为负：" + prepareByMs);
        }
        if (prepareByMs > leadTimeMs) {
            // 准备截止比提前量还早，等于「允许发布的时间窗是空的」：任务永远在截止之后才被允许跑。
            throw new IllegalArgumentException("prepareByMs（" + prepareByMs + "）不能大于 leadTimeMs（"
                    + leadTimeMs + "）：否则允许发布的时间窗为空，任务永远在截止之后才被允许执行");
        }
    }

    /** 一个周期的时间窗：{@code [effectiveFromMs, effectiveToMs)}，以及它的计算基准。 */
    public record PeriodWindow(String purpose, String periodKey, long effectiveFromMs, long effectiveToMs) {

        public PeriodWindow {
            Objects.requireNonNull(purpose, "purpose");
            Objects.requireNonNull(periodKey, "periodKey");
            if (effectiveToMs <= effectiveFromMs) {
                throw new IllegalArgumentException("周期窗口必须非空：from=" + effectiveFromMs
                        + " to=" + effectiveToMs);
            }
        }

        /**
         * 计算基准时间：<b>取生效起点</b>，不是任务运行时刻。
         *
         * <p>这就是 §8.4 那句「提前一天准备时，用运行时刻会把『活动开始时已满足开服天数』的服错误排除」。
         */
        public long basisMs() {
            return effectiveFromMs;
        }
    }

    /** {@code atMs} 落在哪个周期。 */
    public PeriodWindow windowFor(long atMs) {
        long offsetMs = offset.getTotalSeconds() * 1000L;
        long epochDay = Math.floorDiv(atMs + offsetMs, DAY_MS);
        long periodIndex = Math.floorDiv(epochDay, periodDays);
        long startDay = periodIndex * periodDays;
        long fromMs = startDay * DAY_MS - offsetMs;
        return new PeriodWindow(purpose, LocalDate.ofEpochDay(startDay).toString(), fromMs,
                fromMs + periodDays * DAY_MS);
    }

    /** 紧跟在 {@code atMs} 所在周期之后的那一个周期。 */
    public PeriodWindow nextAfter(long atMs) {
        PeriodWindow current = windowFor(atMs);
        return new PeriodWindow(purpose, nextPeriodKey(current.periodKey()), current.effectiveToMs(),
                current.effectiveToMs() + periodDays * DAY_MS);
    }

    /** 该周期最早可以发布（被任务处理）的时刻。 */
    public long dueAt(PeriodWindow window) {
        return window.effectiveFromMs() - leadTimeMs;
    }

    /** 该周期的准备截止时刻；超过它仍无已发布版本要告警。 */
    public long prepareDeadlineAt(PeriodWindow window) {
        return window.effectiveFromMs() - prepareByMs;
    }

    private String nextPeriodKey(String currentPeriodKey) {
        return LocalDate.parse(currentPeriodKey).plusDays(periodDays).toString();
    }
}