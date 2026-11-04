package com.zyd.game.misc.warzone.sync;

/**
 * 某个用途在某个时刻的<b>就绪结论</b>：本地缓存能不能回答这一问。
 *
 * <p><b>为什么要有它，而不是让调用方 catch 异常</b>：任务书 §8.5 要求
 * 「生效时间到了仍缺版本或摘要不符，明确报告 NOT_READY 并阻止相关活动开始，
 * 不默默用旧版本或临时自行算」。用 {@link com.zyd.game.misc.warzone.WarZoneNotPublishedException}
 * 只能表达「没有」，表达不了「为什么没有」—— 而「还没发布」与「发布过但节点没收到」
 * 的处置完全不同（前者等，后者要告警 + 重拉）。本类型把两者分开，并带上已加载到哪个版本。
 *
 * <p><b>{@code latestVersion} 为什么单独给</b>：它可能<b>大于</b> {@code effectiveVersion}
 * —— 那正是「已预加载未来版本，当前还在用旧版本」的正常状态（§8.5 要求提前预加载）。
 * 两个数分开之后，排查时一眼能看出「节点是否已经拿到了下一期」。
 *
 * @param purpose          用途
 * @param atMs             被问的时刻
 * @param status           结论（只有 {@link Status#READY} 表示可用）
 * @param effectiveVersion {@code atMs} 时刻生效的版本；不可用时为 0
 * @param latestVersion    本地已加载的最大版本；一份都没有时为 0
 * @param reason           人可读的原因（{@code READY} 时为空串）
 */
public record Readiness(String purpose, long atMs, Status status, long effectiveVersion, long latestVersion,
                        String reason) {

    /** 结论。前缀 {@code NOT_READY_} 是有意的：日志里搜这个词就能捞出所有「活动被拦住」的原因。 */
    public enum Status {
        /** 本地有一份覆盖 {@code atMs} 且摘要自洽的版本。 */
        READY,
        /** 本地一份都没加载过（刷新还没成功过，或这个用途从未发布）。 */
        NOT_READY_NO_DATA,
        /** 加载过版本，但没有一个覆盖 {@code atMs}（典型是「生效时刻到了，这个周期没发出来」）。 */
        NOT_READY_MISSING_VERSION,
        /** 覆盖 {@code atMs} 的那一份摘要与内容不符（传输截断 / 存储被改），<b>已拒绝使用</b>。 */
        NOT_READY_DIGEST_MISMATCH,
        /** 同一版本号收到了两份不同内容，无法判断哪份权威。 */
        NOT_READY_VERSION_CONFLICT
    }

    public Readiness {
        if (purpose == null) {
            throw new IllegalArgumentException("purpose 不能为 null");
        }
        if (reason == null) {
            reason = "";
        }
    }

    public boolean ready() {
        return status == Status.READY;
    }

    /** 一行式摘要，便于日志与告警正文（不要用它做判断，判断用 {@link #ready()}）。 */
    public String describe() {
        return "purpose=" + purpose + " atMs=" + atMs + " status=" + status
                + " effective=v" + effectiveVersion + " latest=v" + latestVersion
                + (reason.isEmpty() ? "" : " reason=" + reason);
    }
}
