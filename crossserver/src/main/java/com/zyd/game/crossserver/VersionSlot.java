package com.zyd.game.crossserver;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 一个 {@code snapshotVersion} 的运行槽：装它包含的那些逻辑战区单元，并管理它们的生命周期。
 *
 * <p><b>为什么版本要分槽</b>：换期时旧期还要把已开始的对局与结算跑完。把新旧两期放进同一个
 * 容器里，只能靠「每个方法都带版本号」来隔离 —— 而漏掉一处就是跨期混算。
 * 分槽之后，「这一期的状态」与「那一期的状态」在类型层面就是两个对象。
 *
 * <p><b>状态机</b>：{@code NEW → ACTIVE → DRAINING → UNLOADED}，另有失联路径
 * {@code * → UNLOADED}（走 {@link #fence()}）。
 * <ul>
 *   <li>只有 {@code ACTIVE} 接新请求；{@code DRAINING} 只允许结算类操作由业务自己判断，
 *       宿主层不再转发新请求（见 {@code ShardedCrossServerRouter}）；</li>
 *   <li>{@code DRAINING} 不能再回到 {@code ACTIVE}：交接中的状态被复活，会让两台进程都认为自己在服务；</li>
 *   <li>{@code UNLOADED} 之后所有回调都不再执行（重复卸载是安全的）。</li>
 * </ul>
 *
 * <p><b>为什么回调在锁外执行</b>：{@code onFlushBeforeHandoff()} 可能要几百毫秒（刷库）。
 * 持锁调用会同时挡住路由查询（每次入站都要读槽状态），把一次刷库放大成一次全服卡顿。
 *
 * <p><b>为什么卸载分「整槽」与「按组」两种</b>：交接（切主/接管）是<b>一组</b>换归属，
 * 而一个槽里可能装着同版本的多个组。用整槽卸载表达「一组交接」会把同机其它组一起停掉
 * （2026-12-10 端到端实测：切走一组 → 整版本 UNLOADED → 其余组永久不可服务）。
 * 所以交接走 {@link #drainUnit(int)} / {@link #flushUnit(int)} / {@link #releaseUnit(int)}，
 * 整槽的 {@link #beginDraining()} / {@link #unload()} 只留给「该期整体结束」与关服。
 *
 * <p><b>并发</b>：{@link ReentrantLock} 保护状态与单元表；单元表在按组释放时会减少，
 * 整槽卸载时整体清空。
 */
public final class VersionSlot {

    /** 槽状态。 */
    public enum State {
        /** 刚创建，尚未接客。 */
        NEW,
        /** 接新请求。 */
        ACTIVE,
        /** 只收尾：不再接新请求。 */
        DRAINING,
        /** 已卸载（含失联自裁）。 */
        UNLOADED
    }

    private final String purpose;

    private final long snapshotVersion;

    private final ReentrantLock lock = new ReentrantLock();

    private final Map<Integer, WarZoneUnit> units = new LinkedHashMap<>();

    /**
     * 正在按组交接的组号。
     *
     * <p>只用于两件事：① {@link #drainUnit(int)} 重复调用时不再重复触发 {@code onDraining()}
     * （交接失败重试会把同一组再走一遍）；② 诊断/用例观察。它<b>不</b>参与「能否接客」的判定 ——
     * 那个由租约（{@code LeaseRegistry.serves}）决定。
     */
    private final java.util.Set<Integer> handingOff = new java.util.LinkedHashSet<>();

    private State state = State.NEW;

    public VersionSlot(String purpose, long snapshotVersion) {
        Objects.requireNonNull(purpose, "purpose");
        if (purpose.isBlank()) {
            throw new IllegalArgumentException("purpose 不能为空");
        }
        if (snapshotVersion <= 0) {
            throw new IllegalArgumentException("snapshotVersion 必须为正：" + snapshotVersion);
        }
        this.purpose = purpose;
        this.snapshotVersion = snapshotVersion;
    }

    public String purpose() {
        return purpose;
    }

    public long snapshotVersion() {
        return snapshotVersion;
    }

    public State state() {
        lock.lock();
        try {
            return state;
        } finally {
            lock.unlock();
        }
    }

    /** 登记一个单元（同一组号重复登记直接拒绝：那意味着两套状态在同一个组上）。 */
    public void registerUnit(int groupIndex, WarZoneUnit unit) {
        Objects.requireNonNull(unit, "unit");
        lock.lock();
        try {
            if (state == State.UNLOADED) {
                throw new IllegalStateException("槽 " + purpose + "@v" + snapshotVersion + " 已卸载，不能再登记单元");
            }
            WarZoneUnit previous = units.putIfAbsent(groupIndex, unit);
            if (previous != null && previous != unit) {
                throw new IllegalStateException("槽 " + purpose + "@v" + snapshotVersion + " 的第 " + groupIndex
                        + " 组已经有单元实例：同一组只能有一套状态");
            }
            // 这一组可能刚交接出去、又被派回来：清掉交接标记，否则诊断会以为它还在交接。
            handingOff.remove(groupIndex);
        } finally {
            lock.unlock();
        }
    }

    /** 取单元。 */
    public Optional<WarZoneUnit> unit(int groupIndex) {
        lock.lock();
        try {
            return Optional.ofNullable(units.get(groupIndex));
        } finally {
            lock.unlock();
        }
    }

    /** 已登记的组号（升序）。 */
    public List<Integer> groupIndexes() {
        lock.lock();
        try {
            List<Integer> indexes = new ArrayList<>(units.keySet());
            indexes.sort(Integer::compare);
            return List.copyOf(indexes);
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------ 按组交接

    /**
     * 让<b>一个组</b>进入交接：标记该组并通知它跑结算；<b>不改槽状态</b>，同版本其它组照常服务。
     *
     * <p><b>为什么不动槽状态</b>：槽状态是「这一期还接不接客」，而交接只涉及一个组。
     * 把槽置 {@code DRAINING} 会让路由对同版本所有组回 {@code MIGRATING}（实测就是「切一组、全版本停」）。
     *
     * <p><b>幂等</b>：已在该组的交接中时不重复调 {@code onDraining()}（交接失败重试会再走一遍）。
     *
     * @return {@code true} = 本次新标记（首次进入交接）
     */
    public boolean drainUnit(int groupIndex) {
        WarZoneUnit unit;
        lock.lock();
        try {
            unit = units.get(groupIndex);
            if (unit == null || !handingOff.add(groupIndex)) {
                return false;
            }
        } finally {
            lock.unlock();
        }
        unit.onDraining();
        return true;
    }

    /**
     * 刷<b>一个组</b>的库（交接前）。
     *
     * @throws RuntimeException 该组刷库失败 —— 宿主不得上报 FLUSHED
     */
    public void flushUnit(int groupIndex) {
        unit(groupIndex).ifPresent(WarZoneUnit::onFlushBeforeHandoff);
    }

    /**
     * 释放<b>一个组</b>：调 {@code onUnload()} 并把它从槽里移除。
     *
     * <p>槽里没有组了、且整槽已进入 {@code DRAINING}（该期整体结束）时，顺手把整槽置为
     * {@code UNLOADED} —— 那是「换期收尾」的终点，不再需要单独的整槽卸载调用。
     */
    public void releaseUnit(int groupIndex) {
        WarZoneUnit unit;
        lock.lock();
        try {
            unit = units.remove(groupIndex);
            handingOff.remove(groupIndex);
            if (units.isEmpty() && state == State.DRAINING) {
                state = State.UNLOADED;
            }
        } finally {
            lock.unlock();
        }
        if (unit != null) {
            unit.onUnload();
        }
    }

    /** 该组是否正在交接（诊断/用例用；<b>不</b>参与接客判定）。 */
    public boolean isHandingOff(int groupIndex) {
        lock.lock();
        try {
            return handingOff.contains(groupIndex);
        } finally {
            lock.unlock();
        }
    }

    /** 槽里是否已没有单元。 */
    public boolean hasNoUnits() {
        lock.lock();
        try {
            return units.isEmpty();
        } finally {
            lock.unlock();
        }
    }

    /** 接客。 */
    public void activate() {
        lock.lock();
        try {
            if (state == State.ACTIVE) {
                return;
            }
            if (state != State.NEW) {
                throw new IllegalStateException("槽 " + purpose + "@v" + snapshotVersion + " 当前是 " + state
                        + "，不能回到 ACTIVE（交接中的槽被复活会让两台进程同时认为自己在服务）");
            }
            state = State.ACTIVE;
        } finally {
            lock.unlock();
        }
    }

    /** 进入收尾：不再接新请求，通知各单元跑结算。 */
    public void beginDraining() {        List<WarZoneUnit> snapshot;
        lock.lock();
        try {
            if (state == State.DRAINING || state == State.UNLOADED) {
                return;
            }
            state = State.DRAINING;
            snapshot = new ArrayList<>(units.values());
        } finally {
            lock.unlock();
        }
        for (WarZoneUnit unit : snapshot) {
            unit.onDraining();
        }
    }

    /**
     * 刷库（交接前 / 关服前）。
     *
     * @throws RuntimeException 任一单元刷库失败：宿主不得上报 FLUSHED
     */
    public void flush() {
        for (WarZoneUnit unit : snapshotUnits()) {
            unit.onFlushBeforeHandoff();
        }
    }

    /** 正常卸载：调 {@code onUnload} 并清空单元表。 */
    public void unload() {
        release(WarZoneUnit::onUnload);
    }

    /**
     * 失联自裁：<b>不刷库</b>，直接释放。
     *
     * <p>为什么与 {@link #unload()} 分开：代次已被别人推进时刷库可能覆盖新主的数据，
     * 而「不刷」最多丢一个内存窗口内的增量（业务若要求不丢，应在 {@code handle} 里就落库）。
     */
    public void fence() {
        release(WarZoneUnit::onFenced);
    }

    private void release(java.util.function.Consumer<WarZoneUnit> hook) {
        List<WarZoneUnit> snapshot;
        lock.lock();
        try {
            if (state == State.UNLOADED) {
                return;
            }
            state = State.UNLOADED;
            snapshot = new ArrayList<>(units.values());
            units.clear();
        } finally {
            lock.unlock();
        }
        RuntimeException first = null;
        for (WarZoneUnit unit : snapshot) {
            try {
                hook.accept(unit);
            } catch (RuntimeException e) {
                if (first == null) {
                    first = e;
                }
            }
        }
        if (first != null) {
            throw first;
        }
    }

    private List<WarZoneUnit> snapshotUnits() {
        lock.lock();
        try {
            return new ArrayList<>(units.values());
        } finally {
            lock.unlock();
        }
    }
}
