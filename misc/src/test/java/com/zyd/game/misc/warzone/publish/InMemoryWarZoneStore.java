package com.zyd.game.misc.warzone.publish;

import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZoneNotPublishedException;
import com.zyd.game.misc.warzone.WarZoneQuery;
import com.zyd.game.misc.warzone.WarZoneRef;
import com.zyd.game.misc.warzone.WarZoneSnapshot;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 用例用的<b>内存实现</b>：同时实现仓储与查询两个契约。
 *
 * <p><b>它为什么在测试树里</b>：契约要能被验证「可实现」，否则接口只是愿望。
 * 真正的存储适配器（MySQL / Redis / 文件）由各角色的组合根提供，那时这个类仍有用 ——
 * 它是「不连库的查询测试样例」，正好满足任务书 §8.2 的验收：GM 侧不碰游戏服资源库。
 *
 * <p><b>它验证了契约里三条容易漏的语义</b>：
 * <ul>
 *   <li>版本号由<b>实现</b>分配（JVM 计数器会被重启清零，所以状态必须跟着数据走）；</li>
 *   <li>乐观锁：{@code expectedRevision} 不一致就返回冲突且<b>不写入</b>；</li>
 *   <li>衔接：新版本开始时上一版本必须结束，见 {@link EffectiveWindows}。</li>
 * </ul>
 *
 * <p><b>并发</b>：用 {@link ReentrantLock} 而不是 {@code synchronized}（本仓库禁用
 * {@code synchronized}）。注意这里的锁<b>只保护单进程</b> —— 多节点部署时唯一性必须由存储
 * 的事务保证，本类不宣称能替代它。
 */
public final class InMemoryWarZoneStore implements WarZoneRepository, WarZoneQuery {

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, List<WarZoneSnapshot>> versions = new HashMap<>();
    private final Map<String, Long> revisions = new HashMap<>();

    @Override
    public Optional<WarZoneSnapshot> latest(String purpose) {
        lock.lock();
        try {
            List<WarZoneSnapshot> list = versions.get(purpose);
            if (list == null || list.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(list.get(list.size() - 1));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<WarZoneSnapshot> snapshot(String purpose, long snapshotVersion) {
        lock.lock();
        try {
            List<WarZoneSnapshot> list = versions.get(purpose);
            if (list == null) {
                return Optional.empty();
            }
            for (WarZoneSnapshot snapshot : list) {
                if (snapshot.snapshotVersion() == snapshotVersion) {
                    return Optional.of(snapshot);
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

    /**
     * 用例便利重载：等价于以 {@code "test"} 作为操作来源。
     *
     * <p>契约要求 {@code operator} 必填；本替身<b>不记录发布记录</b>（那是真实存储的职责），
     * 所以这里只是让调用点少写一个字符串。
     */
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
                return PublishResult.conflict(current,
                        "修订号已变化：期望 " + expectedRevision + "，当前 " + current);
            }
            if (!list.isEmpty()) {
                WarZoneSnapshot last = list.get(list.size() - 1);
                // 同期重发 / 落在上一版显式区间内部 = 替换一份已发布的权威内容，必须显式 FORCE
                if (mode != PublishMode.FORCE && PublishMode.replacesPublishedContent(last.periodKey(),
                        last.effectiveFromMs(), last.effectiveToMs(), plan.periodKey(), effectiveFromMs)) {
                    throw new IllegalArgumentException("同期重发或在生效期内替换必须显式 FORCE："
                            + "当前版本 v" + last.snapshotVersion() + "（周期 " + last.periodKey()
                            + "，生效 [" + last.effectiveFromMs() + "," + last.effectiveToMs() + ")），"
                            + "新版本周期 " + plan.periodKey() + "，起点 " + effectiveFromMs
                            + "。这会把当前这一期切成两段，确认要改请用 FORCE");
                }
                long end = EffectiveWindows.replacedEnd(last.effectiveFromMs(), effectiveFromMs);
                list.set(list.size() - 1, trimEnd(last, end));
            }
            long version = list.isEmpty() ? 1L : list.get(list.size() - 1).snapshotVersion() + 1L;
            WarZoneSnapshot created = WarZoneSnapshot.of(plan, version, effectiveFromMs, effectiveToMs);
            list.add(created);
            revisions.put(purpose, current + 1L);
            return PublishResult.published(current + 1L, version);
        } finally {
            lock.unlock();
        }
    }

    private static WarZoneSnapshot trimEnd(WarZoneSnapshot snapshot, long newEnd) {
        return new WarZoneSnapshot(snapshot.purpose(), snapshot.periodKey(), snapshot.snapshotVersion(),
                snapshot.directoryVersion(), snapshot.ruleVersion(), snapshot.effectiveFromMs(), newEnd,
                snapshot.warZones(), snapshot.digest());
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