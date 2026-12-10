package com.zyd.game.gameserver.user.playstate;

import java.util.ArrayList;
import java.util.Date;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * <b>一个玩家的状态集合（带 5 秒刷新节流）</b>：{@link PlayState} → {@link OwnerPlayState}。
 *
 * <p><b>为什么要有节流</b>：登录校验、聊天校验、GM 查询都会问"他现在被封了吗"。
 * 每次都查库会让一次登录多出几条 SQL，而封禁是<b>秒级</b>生效需求，不是毫秒级。
 * 5 秒的代价是"GM 封人后最多 5 秒才生效"，换来的是"不查库"。
 * 需要立即生效时用 {@link #forceUpdate()}。
 *
 * <p><b>刷新是"合并"而不是"替换"</b>：库里删掉的行从 map 里移除，其余保留原对象；
 * 这样 {@link #getPlayState(PlayState)} 拿到的引用不会因为一次刷新而全部换新。
 *
 * <p><b>并发</b>：{@code synchronized} 在<b>本类</b>里用不到 —— 模块约定禁用 {@code synchronized}，
 * 所以三个入口都走同一把 {@link java.util.concurrent.locks.ReentrantLock}；
 * {@code ownerPlayStateMap} 的读路径（{@link #isEffective} / {@link #getRemainSeconds}）
 * 也在这把锁里，因为它们会触发 {@code tryUpdate()}（写）。
 */
public final class OwnerPlayStates {

    private static final long UPDATE_INTERVAL_NS = TimeUnit.SECONDS.toNanos(5);

    private final long ownerId;

    private final PlayStateRowSource rowSource;

    private final Map<PlayState, OwnerPlayState> ownerPlayStateMap = new EnumMap<PlayState, OwnerPlayState>(PlayState.class);

    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();

    private long latestUpdateTimeNS = -1L;

    public OwnerPlayStates(long ownerId, PlayStateRowSource rowSource) {
        this.ownerId = ownerId;
        this.rowSource = rowSource;
    }

    /** 立即重新读库并合并。 */
    public OwnerPlayStates forceUpdate() {
        lock.lock();
        try {
            this.latestUpdateTimeNS = System.nanoTime();
            List<OwnerPlayState> rows = rowSource.select(ownerId);
            if (rows == null) {
                throw new IllegalStateException("<OwnerPlayStates> 数据来源返回 null（契约要求空时返回空列表），ownerId=" + ownerId);
            }
            Map<PlayState, OwnerPlayState> loaded = new EnumMap<PlayState, OwnerPlayState>(PlayState.class);
            for (OwnerPlayState row : rows) {
                if (row != null && row.getPlayState() != null) {
                    loaded.put(row.getPlayState(), row);
                }
            }
            for (Iterator<Map.Entry<PlayState, OwnerPlayState>> it = ownerPlayStateMap.entrySet().iterator(); it.hasNext();) {
                if (!loaded.containsKey(it.next().getKey())) {
                    it.remove();
                }
            }
            ownerPlayStateMap.putAll(loaded);
            return this;
        } finally {
            lock.unlock();
        }
    }

    /** 距上次刷新超过 5 秒才真的查库（首次必查）。 */
    public OwnerPlayStates tryUpdate() {
        lock.lock();
        try {
            if (latestUpdateTimeNS <= 0 || System.nanoTime() - latestUpdateTimeNS >= UPDATE_INTERVAL_NS) {
                return forceUpdate();
            }
            return this;
        } finally {
            lock.unlock();
        }
    }

    /** 当前生效的状态列表（诊断/展示用）。 */
    public List<OwnerPlayState> getEffectivePlayStateList() {
        lock.lock();
        try {
            List<OwnerPlayState> result = new ArrayList<OwnerPlayState>();
            for (OwnerPlayState state : ownerPlayStateMap.values()) {
                if (state.isEffective()) {
                    result.add(state);
                }
            }
            return result;
        } finally {
            lock.unlock();
        }
    }

    /** 某个状态当前是否生效（查不到该行 → 不生效）。 */
    public boolean isEffective(PlayState playState) {
        return getPlayState(playState).isEffective();
    }

    public boolean isForever(PlayState playState) {
        return getPlayState(playState).isForever();
    }

    public long getRemainSeconds(PlayState playState) {
        return getPlayState(playState).getRemainSeconds();
    }

    /**
     * 取某个状态；<b>查不到时返回一条"不生效"的占位记录</b>（不是 {@code null}）。
     *
     * <p>占位记录会被写进 map —— 外部实现也这么做。好处是调用方不用到处判 {@code null}；
     * 代价是"没有这条记录"与"有记录但不生效"在 map 里长得一样。这不影响判定
     * （两者都是 {@code isEffective() == false}），所以保留。
     */
    public OwnerPlayState getPlayState(PlayState playState) {
        lock.lock();
        try {
            this.tryUpdate();
            OwnerPlayState state = ownerPlayStateMap.get(playState);
            if (state == null) {
                state = OwnerPlayState.none(ownerId, playState, new Date());
                ownerPlayStateMap.put(playState, state);
            }
            return state;
        } finally {
            lock.unlock();
        }
    }
}