package com.zyd.game.rpc.warzone;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZoneNotPublishedException;
import com.zyd.game.misc.warzone.WarZoneQuery;
import com.zyd.game.misc.warzone.WarZoneRef;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.publish.EffectiveWindows;
import com.zyd.game.misc.warzone.publish.PublishMode;
import com.zyd.game.misc.warzone.publish.PublishResult;
import com.zyd.game.misc.warzone.publish.WarZoneRepository;

/**
 * 用例用的内存仓储（同时实现仓储与查询：端到端要验证「发布后能读回」）。
 *
 * <p><b>它只读 misc 的公开契约</b>：如果写它的时候需要猜某个语义，说明契约缺信息。
 * 特别地，{@code append} 里「先判幂等、再判乐观锁」的顺序是
 * {@link WarZoneRepository#append} 明确要求的 —— 顺序写反时
 * {@code PublishRetrySemanticsTest} 会红。
 *
 * <p><b>并发</b>：{@link ReentrantLock}（本仓库禁用 {@code synchronized}）。
 */
final class TestWarZoneStore implements WarZoneRepository, WarZoneQuery {

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, List<WarZoneSnapshot>> versions = new HashMap<>();
    private final Map<String, Long> revisions = new HashMap<>();

    @Override
    public Optional<WarZoneSnapshot> latest(String purpose) {
        lock.lock();
        try {
            List<WarZoneSnapshot> list = versions.get(purpose);
            return list == null || list.isEmpty() ? Optional.empty() : Optional.of(list.get(list.size() - 1));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<WarZoneSnapshot> snapshot(String purpose, long snapshotVersion) {
        lock.lock();
        try {
            List<WarZoneSnapshot> list = versions.get(purpose);
            if (list != null) {
                for (WarZoneSnapshot snapshot : list) {
                    if (snapshot.snapshotVersion() == snapshotVersion) {
                        return Optional.of(snapshot);
                    }
                }
            }
            return Optional.empty();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<WarZoneSnapshot> history(String purpose, long fromMs, long toMs) {
        lock.lock();
        try {
            List<WarZoneSnapshot> list = versions.get(purpose);
            if (list == null) {
                return List.of();
            }
            List<WarZoneSnapshot> matched = new ArrayList<>();
            for (WarZoneSnapshot snapshot : list) {
                long end = snapshot.effectiveToMs() == -1 ? Long.MAX_VALUE : snapshot.effectiveToMs();
                if (snapshot.effectiveFromMs() < toMs && end > fromMs) {
                    matched.add(snapshot);
                }
            }
            return Collections.unmodifiableList(matched);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public long currentRevision(String purpose) {
        lock.lock();
        try {
            return revisions.getOrDefault(purpose, 0L);
        } finally {
            lock.unlock();
        }
    }

    /** 用例便利重载：以 {@code "test"} 作为操作来源（本替身不记发布记录）。 */
    public PublishResult append(String purpose, PartitionPlan plan, long effectiveFromMs, long effectiveToMs,
                                long expectedRevision) {
        return append(purpose, plan, effectiveFromMs, effectiveToMs, expectedRevision, "test", PublishMode.NORMAL);
    }

    public PublishResult append(String purpose, PartitionPlan plan, long effectiveFromMs, long effectiveToMs,
                                long expectedRevision, String operator) {
        return append(purpose, plan, effectiveFromMs, effectiveToMs, expectedRevision, operator, PublishMode.NORMAL);
    }

    @Override
    public PublishResult append(String purpose, PartitionPlan plan, long effectiveFromMs, long effectiveToMs,
                                long expectedRevision, String operator, PublishMode mode) {
        lock.lock();
        try {
            long current = revisions.getOrDefault(purpose, 0L);
            List<WarZoneSnapshot> list = versions.computeIfAbsent(purpose, key -> new ArrayList<>());
            // 先判幂等、再判乐观锁（顺序是 WarZoneRepository#append 的契约）：
            // 响应丢失后的重试手里还是旧修订号，先判修订号会让它一直冲突。
            if (!list.isEmpty()) {
                WarZoneSnapshot last = list.get(list.size() - 1);
                if (last.digest().equals(plan.digest()) && last.periodKey().equals(plan.periodKey())) {
                    return PublishResult.idempotent(current, last.snapshotVersion());
                }
            }
            if (current != expectedRevision) {
                return PublishResult.conflict(current, "修订号已变化：期望 " + expectedRevision + "，当前 " + current);
            }
            if (!list.isEmpty()) {
                WarZoneSnapshot last = list.get(list.size() - 1);
                long end = EffectiveWindows.replacedEnd(last.effectiveFromMs(), effectiveFromMs);
                list.set(list.size() - 1, new WarZoneSnapshot(last.purpose(), last.periodKey(),
                        last.snapshotVersion(), last.directoryVersion(), last.ruleVersion(),
                        last.effectiveFromMs(), end, last.warZones(), last.digest()));
            }
            long version = list.isEmpty() ? 1L : list.get(list.size() - 1).snapshotVersion() + 1L;
            list.add(WarZoneSnapshot.of(plan, version, effectiveFromMs, effectiveToMs));
            revisions.put(purpose, current + 1L);
            return PublishResult.published(current + 1L, version);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public WarZoneSnapshot snapshotFor(String purpose, long atMs) {
        lock.lock();
        try {
            List<WarZoneSnapshot> list = versions.get(purpose);
            if (list != null) {
                for (WarZoneSnapshot snapshot : list) {
                    if (snapshot.effectiveAt(atMs)) {
                        return snapshot;
                    }
                }
            }
            throw new WarZoneNotPublishedException(purpose, atMs);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<WarZoneSnapshot> latestFor(String purpose) {
        return latest(purpose);
    }

    @Override
    public Optional<WarZoneSnapshot> versionFor(String purpose, long snapshotVersion) {
        return snapshot(purpose, snapshotVersion);
    }

    @Override
    public WarZoneRef warZoneOf(String purpose, long atMs, int zoneId) {
        return snapshotFor(purpose, atMs).warZoneOf(zoneId);
    }
}