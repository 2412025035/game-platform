package com.zyd.game.misc.warzone.sync;

/**
 * 一次刷新的结果：<b>拉没拉到</b>与<b>本地能不能用</b>是两件事，所以分两个字段。
 *
 * <p><b>为什么失败不抛异常</b>：刷新是周期性的，一次连不上不该让调用线程崩掉；
 * 但把失败吞成「没拉到」又会让人以为「还没发布」。所以这里留了
 * {@link #failure()}（类名 + 消息）和独立的 {@link Outcome#FAILED} —— 调用方可以据此告警，
 * 而不是去猜。
 *
 * @param purpose        用途
 * @param atMs           这次刷新关心的时刻（决定 {@code readiness} 问的是哪个时刻）
 * @param outcome        拉取结果
 * @param fetchedVersion 拉到的版本号；{@link Outcome#NOTHING_PUBLISHED} / {@link Outcome#FAILED} 时为 0
 * @param readiness      刷新之后本地缓存的就绪结论
 * @param failure        传输 / 来源故障的描述（类名 + 消息）；其余情况为空串
 */
public record SyncReport(String purpose, long atMs, Outcome outcome, long fetchedVersion,
                         Readiness readiness, String failure) {

    public enum Outcome {
        /** 拉到新版本并已存入本地缓存。 */
        UPDATED,
        /** 拉到的是本地已有的同一版本（内容一致），缓存不变。 */
        UNCHANGED,
        /** 来源明确表示这个用途还没有任何已发布版本。 */
        NOTHING_PUBLISHED,
        /** 来源不可用（网络 / 服务端错误）。<b>这不等于「没发布」</b>。 */
        FAILED
    }

    public SyncReport {
        if (failure == null) {
            failure = "";
        }
    }

    /** 本地缓存能不能回答 {@code atMs}（与本次刷新是否成功无关，见类型注释）。 */
    public boolean ready() {
        return readiness.ready();
    }

    /** 本次刷新是否失败（失败时 {@link #ready()} 仍可能为 true —— 那是「用着旧数据但刷新挂了」）。 */
    public boolean failed() {
        return outcome == Outcome.FAILED;
    }

    /** 一行式摘要（日志 / 告警正文；判断用 {@link #ready()} 与 {@link #failed()}）。 */
    public String describe() {
        return "sync purpose=" + purpose + " outcome=" + outcome + " fetched=v" + fetchedVersion
                + (failure.isEmpty() ? "" : " failure=" + failure)
                + " | " + readiness.describe();
    }
}
