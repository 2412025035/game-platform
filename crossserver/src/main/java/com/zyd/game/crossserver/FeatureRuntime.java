package com.zyd.game.crossserver;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 一个 purpose 的运行时：管理它的多个 {@link VersionSlot}，并保证「同一时刻只有一个 ACTIVE 槽」。
 *
 * <p><b>为什么「只有一个 ACTIVE」是框架保证而不是调用方自觉</b>：两个 ACTIVE 槽意味着同一个逻辑战区
 * 可能同时被两个版本的服务处理 —— 表现为「上半场按 A 版本匹配、下半场按 B 版本发奖」，
 * 而两边都不报错。所以 {@link #activate(long)} 会主动把其它 ACTIVE 槽转成 DRAINING。
 *
 * <p><b>并发</b>：槽表用 {@link ReentrantLock} 保护；槽自身线程安全。
 * 槽内回调在锁外执行（理由见 {@link VersionSlot}）。
 */
public final class FeatureRuntime {

    private final String purpose;

    private final FeatureLifecycleType lifecycle;

    private final ReentrantLock lock = new ReentrantLock();

    private final Map<Long, VersionSlot> slots = new LinkedHashMap<>();

    public FeatureRuntime(String purpose, FeatureLifecycleType lifecycle) {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(lifecycle, "lifecycle");
        if (purpose.isBlank()) {
            throw new IllegalArgumentException("purpose 不能为空");
        }
        this.purpose = purpose;
        this.lifecycle = lifecycle;
    }

    public String purpose() {
        return purpose;
    }

    public FeatureLifecycleType lifecycle() {
        return lifecycle;
    }

    /** 取该版本的槽；不存在则创建一个（{@code NEW}）。 */
    public VersionSlot slotFor(long snapshotVersion) {
        lock.lock();
        try {
            return slots.computeIfAbsent(snapshotVersion, version -> new VersionSlot(purpose, version));
        } finally {
            lock.unlock();
        }
    }

    /** 取该版本的槽（不存在返回空，不创建）。 */
    public Optional<VersionSlot> slot(long snapshotVersion) {
        lock.lock();
        try {
            return Optional.ofNullable(slots.get(snapshotVersion));
        } finally {
            lock.unlock();
        }
    }

    /** 当前 ACTIVE 的版本；没有则空。 */
    public Optional<Long> activeVersion() {
        lock.lock();
        try {
            for (VersionSlot slot : slots.values()) {
                if (slot.state() == VersionSlot.State.ACTIVE) {
                    return Optional.of(slot.snapshotVersion());
                }
            }
            return Optional.empty();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 让某个版本接客，并把其它 ACTIVE 槽转成 DRAINING。
     *
     * @throws IllegalStateException 目标槽已是 DRAINING / UNLOADED（不能复活）
     */
    public void activate(long snapshotVersion) {
        VersionSlot target = slotFor(snapshotVersion);
        List<VersionSlot> toDrain = new ArrayList<>();
        lock.lock();
        try {
            for (VersionSlot slot : slots.values()) {
                if (slot.snapshotVersion() != snapshotVersion && slot.state() == VersionSlot.State.ACTIVE) {
                    toDrain.add(slot);
                }
            }
            target.activate();
        } finally {
            lock.unlock();
        }
        for (VersionSlot slot : toDrain) {
            slot.beginDraining();
        }
    }

    /** 取单元（跨版本查找：同组只在所属版本里存在）。 */
    public Optional<WarZoneUnit> unit(long snapshotVersion, int groupIndex) {
        return slot(snapshotVersion).flatMap(slot -> slot.unit(groupIndex));
    }

    /** 所有槽（按版本升序）。 */
    public List<VersionSlot> slots() {
        lock.lock();
        try {
            List<Long> versions = new ArrayList<>(slots.keySet());
            versions.sort(Long::compare);
            List<VersionSlot> ordered = new ArrayList<>(versions.size());
            for (long version : versions) {
                ordered.add(slots.get(version));
            }
            return List.copyOf(ordered);
        } finally {
            lock.unlock();
        }
    }

    /** 刷某个版本（交接前）。 */
    public void flush(long snapshotVersion) {
        slot(snapshotVersion).ifPresent(VersionSlot::flush);
    }

    /** 卸载某个版本。 */
    public void unload(long snapshotVersion) {
        slot(snapshotVersion).ifPresent(VersionSlot::unload);
    }

    /**
     * 忘掉一个已卸载的槽（下次获得租约时重新创建）。
     *
     * <p><b>为什么需要它</b>：失联自裁会把槽置为 {@code UNLOADED}，而 {@code UNLOADED} 不能复活
     * （那会让交接中的状态被冒充）。若之后控制面又把这一组还给我们，必须拿到一个全新的槽。
     * 只允许忘掉已卸载的槽：忘掉 ACTIVE 的槽等于主动丢状态。
     */
    public void forget(long snapshotVersion) {
        lock.lock();
        try {
            VersionSlot slot = slots.get(snapshotVersion);
            if (slot != null && slot.state() == VersionSlot.State.UNLOADED) {
                slots.remove(snapshotVersion);
            }
        } finally {
            lock.unlock();
        }
    }

    /** 失联自裁某个版本。 */
    public void fence(long snapshotVersion) {
        slot(snapshotVersion).ifPresent(VersionSlot::fence);
    }

    /** 进入收尾（不卸载）。 */
    public void drain(long snapshotVersion) {
        slot(snapshotVersion).ifPresent(VersionSlot::beginDraining);
    }

    /** 按组进入交接：只影响这一组，同版本其它组照常服务。 */
    public boolean drainUnit(long snapshotVersion, int groupIndex) {
        return slot(snapshotVersion).map(slot -> slot.drainUnit(groupIndex)).orElse(false);
    }

    /** 按组刷库（交接前）；抛异常表示这一组没刷成，宿主不得上报 FLUSHED。 */
    public void flushUnit(long snapshotVersion, int groupIndex) {
        slot(snapshotVersion).ifPresent(slot -> slot.flushUnit(groupIndex));
    }

    /** 按组释放（交接完成 / 该组被切走）：只移除这一组，槽空且 DRAINING 时才整槽卸载。 */
    public void releaseUnit(long snapshotVersion, int groupIndex) {
        slot(snapshotVersion).ifPresent(slot -> slot.releaseUnit(groupIndex));
    }

    /** 业务侧静默钩子：让该组把「自己拆出去的桶」也等静默（框架只等得了组级 Actor）。 */
    public void quiesceUnit(long snapshotVersion, int groupIndex) {
        unit(snapshotVersion, groupIndex).ifPresent(WarZoneUnit::quiesce);
    }

    /** 该组的对账摘要（空串 = 不支持对账）。 */
    public String stateDigestOf(long snapshotVersion, int groupIndex) {
        return unit(snapshotVersion, groupIndex).map(WarZoneUnit::stateDigest).orElse("");
    }

    /** 刷并卸载全部槽（关服顺序：先收尾、再刷、再卸）。 */
    public void flushAndUnloadAll() {
        List<VersionSlot> snapshot = slots();
        RuntimeException first = null;
        for (VersionSlot slot : snapshot) {
            try {
                slot.beginDraining();
                slot.flush();
            } catch (RuntimeException e) {
                if (first == null) {
                    first = e;
                }
            }
        }
        for (VersionSlot slot : snapshot) {
            try {
                slot.unload();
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
}
