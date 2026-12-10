package com.zyd.game.gameserver.user.playstate;

import java.util.Date;

/**
 * <b>某个玩家的某一条状态记录</b>（{@code UserPlayState} 一行 + 读它那一刻的库时间）。
 *
 * <p><b>{@code nowTime} 来自 SQL 的 {@code NOW()}，不是本机时钟</b>：多台机器时钟不一致时，
 * 用本机时钟会让"同一时刻不同进程对'封禁是否还有效'给出不同答案"。这也是
 * {@link #isEffective()} / {@link #getRemainSeconds()} 都基于它的原因。
 *
 * <p><b>不可变</b>：字段全 {@code final}。刷新时整体替换对象，而不是原地改时间 ——
 * 原地改会让正在读它的线程看到"半新半旧"的组合。
 *
 * <p><b>并发</b>：不可变，可被任意线程共享。
 */
public final class OwnerPlayState {

    private final long id;

    private final PlayState playState;

    private final boolean forever;

    private final Date startTime;

    private final Date endTime;

    private final Date nowTime;

    public OwnerPlayState(long id, PlayState playState, boolean forever,
                          Date startTime, Date endTime, Date nowTime) {
        this.id = id;
        this.playState = playState;
        this.forever = forever;
        this.startTime = startTime;
        this.endTime = endTime;
        this.nowTime = nowTime;
    }

    /** 一条"不存在"的占位记录：状态正常、不生效。用于查不到行时避免到处判 {@code null}。 */
    public static OwnerPlayState none(long id, PlayState playState, Date nowTime) {
        return new OwnerPlayState(id, playState, false, nowTime, nowTime, nowTime);
    }

    public long getId() {
        return id;
    }

    public PlayState getPlayState() {
        return playState;
    }

    public boolean isForever() {
        return forever;
    }

    public Date getStartTime() {
        return startTime;
    }

    public Date getEndTime() {
        return endTime;
    }

    /** 剩余秒数：不生效返回 0；永久返回 {@link Long#MAX_VALUE}。 */
    public long getRemainSeconds() {
        if (!isEffective()) {
            return 0;
        }
        if (forever) {
            return Long.MAX_VALUE;
        }
        return (endTime.getTime() - nowTime.getTime()) / 1000L;
    }

    /**
     * 当前是否生效：永久 → 是；否则要求 {@code startTime <= nowTime < endTime}。
     *
     * <p>区间是<b>左闭右开</b>（与外部实现一致）：到期那一刻即失效，不会多封一秒。
     */
    public boolean isEffective() {
        if (forever) {
            return true;
        }
        return !nowTime.before(startTime) && nowTime.before(endTime);
    }

    @Override
    public String toString() {
        return "OwnerPlayState[id=" + id + ", playState=" + playState
                + ", forever=" + forever + ", startTime=" + startTime
                + ", endTime=" + endTime + ", nowTime=" + nowTime + ']';
    }
}