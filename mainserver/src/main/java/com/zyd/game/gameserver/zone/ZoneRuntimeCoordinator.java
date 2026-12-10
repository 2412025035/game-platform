package com.zyd.game.gameserver.zone;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

import org.slf4j.Logger;

import com.zyd.game.gameserver.scheduler.JobContext;
import com.zyd.game.gameserver.scheduler.ScheduleManagement;
import com.zyd.game.gameserver.scheduler.ScheduleType;
import com.zyd.game.gameserver.zone.config.ZoneConfig;
import com.zyd.game.gameserver.zone.config.NodeDirectory;
import com.zyd.game.gameserver.zone.config.ZoneConfigSource;
import com.zyd.game.gameserver.zone.config.ZoneMergeRecord;
import com.zyd.game.gameserver.zone.config.ZoneMergeRecordDiff;
import com.zyd.game.gameserver.zone.config.ZoneResourceConfig;
import com.zyd.game.gameserver.zone.config.ZoneTopologySnapshot;

/**
 * <b>区服运行时的协调者</b>：读配置 → 算差异 → 销毁多余 → 创建缺失 → 原子替换拓扑快照。
 *
 * <p><b>它只做四件事</b>：
 * <ol>
 *   <li><b>差异计算</b>：配置集合 A 与运行集合 B 求差 —— A 有 B 没有的建、B 有 A 没有的删、
 *       两边都有但配置不一致的"重建"（先删后建）；</li>
 *   <li><b>生命周期</b>：销毁分五步（标记 → 摘索引 → close → 等关完 → 通知 {@code onZoneDestroyed}），
 *       创建分四步（造对象 → 入索引 → 通知 {@code onZoneReady}）；单元另有两个时点
 *       （{@code onUnitWillDestroy} 在销毁前、{@code onUnitReady} 在本轮区服全就绪后）；</li>
 *   <li><b>热更</b>：{@code startReloadZoneScheduler} 按固定延迟重跑；配置一致的对象<b>保留</b>，
 *       只把它的配置引用换成最新（{@link Zone#setZoneConfig} / {@link ZoneResource#setResourceConfig}）；</li>
 *   <li><b>拓扑快照</b>：每轮成功后整份替换 {@link ZoneTopologySnapshot}（重定向索引与开服时间都在里面）。</li>
 * </ol>
 *
 * <p><b>并发</b>：{@code updateLock}（{@link ReentrantLock}）串行化"加载/卸载"，热更线程用 {@code tryLock}：
 * 抢不到就<b>跳过这一轮</b>（下一轮再来），而不是排队 —— 排队会让调度线程积压。
 * 查询走 {@link ConcurrentSkipListMap} / {@link ConcurrentHashMap}，不加锁。
 * 模块约定禁用 {@code synchronized}，所以本类一个都没有。
 *
 * <p><b>销毁为什么"等 20 秒"</b>：{@code close()} 只是"开始关"，运行期对象要把在线用户踢掉才算完。
 * 协调者轮询 {@code isClosed()} 最多 20 秒（每 200ms 一次、每 2 秒打一条进度），
 * 超时后<b>照常继续</b>并打一条 INFO 说明还有谁没关完 —— 卡在关服上比"少一次通知"更糟。
 */
final class ZoneRuntimeCoordinator {

    /** 等待运行期对象关完的上限（毫秒）。见类注释"销毁为什么等 20 秒"。 */
    private static final long AWAIT_DESTROY_TIMEOUT_MS = 20_000L;

    private static final long AWAIT_POLL_MS = 200L;

    private static final long AWAIT_LOG_INTERVAL_MS = 2_000L;

    private final Logger logger;

    private final ZoneConfigSource configSource;

    private final LocalZoneMatcher localZoneMatcher;

    private final ListenerNotifier<ZoneLifecycleListener> lifecycleNotifier =
            new ListenerNotifier<ZoneLifecycleListener>("<ZoneRuntimeCoordinator>");

    /** 运行中的区服（按 zoneId 升序迭代，保证查询与日志顺序稳定）。 */
    private final ConcurrentSkipListMap<Integer, Zone> zonesById = new ConcurrentSkipListMap<Integer, Zone>();

    private final Map<String, Zone> zonesByName = new ConcurrentHashMap<String, Zone>();

    /** 运行中的合服单元（按 id 升序）。 */
    private final ConcurrentSkipListMap<Integer, ZoneResource> unitsById =
            new ConcurrentSkipListMap<Integer, ZoneResource>();

    private final AtomicBoolean hasInited = new AtomicBoolean(false);

    private final AtomicBoolean hasDestroyed = new AtomicBoolean(false);

    /** 已成功完成的加载轮数（首次加载算第 1 轮）。 */
    private final AtomicLong loadRoundCount = new AtomicLong();

    /** 当前拓扑快照；每轮成功后整份替换，失败保留上一版。 */
    private volatile ZoneTopologySnapshot snapshot = ZoneTopologySnapshot.empty();

    /**
     * 上一轮<b>成功</b>加载到的合服记录（{@code null} = 还没成功加载过）。
     *
     * <p>只用来在下一轮判断「合服记录变了没有」，从而把「只加一条合服记录会重建整个单元、
     * 踢光在线玩家」这件事打成一条可见的告警（见 {@link ZoneMergeRecordDiff}）。
     */
    private volatile List<ZoneMergeRecord> lastMergeRecords;

    /** 上一轮加载算出的合服记录变化（诊断出口）。 */
    private volatile ZoneMergeRecordDiff lastMergeRecordDiff = ZoneMergeRecordDiff.unchanged();

    private final ReentrantLock updateLock = new ReentrantLock();

    private volatile Future<?> scheduledReloadZoneFuture;

    ZoneRuntimeCoordinator(Logger logger, ZoneConfigSource configSource, LocalZoneMatcher localZoneMatcher) {
        this.logger = logger;
        this.configSource = configSource;
        this.localZoneMatcher = localZoneMatcher == null ? LocalZoneMatcher.acceptAll() : localZoneMatcher;
    }

    void addLifecycleListener(ZoneLifecycleListener listener) {
        this.lifecycleNotifier.add(listener);
    }

    boolean hasInited() {
        return hasInited.get();
    }

    long getLoadRoundCount() {
        return loadRoundCount.get();
    }

    ZoneMergeRecordDiff getLastMergeRecordDiff() {
        return lastMergeRecordDiff;
    }

    /** 「userId → 合服单元」的唯一入口（当前生效的快照）。 */
    ZoneTopologySnapshot snapshot() {
        return snapshot;
    }

    /** 首次加载。重复调用是空操作（{@link AtomicBoolean#compareAndSet}）。 */
    void init() {
        if (hasInited.compareAndSet(false, true)) {
            try {
                loadZoneListInternal(false);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                this.logger.error("<ZoneRuntimeCoordinator> 首次加载区服列表被中断", e);
            }
        }
    }

    /** 销毁：停热更、卸载全部；<b>幂等</b>。 */
    void destroy() {
        if (hasDestroyed.compareAndSet(false, true)) {
            // 先停调度：否则热更线程可能在卸载过程中又加载一遍
            stopReloadZoneScheduler();
            try {
                unloadZoneListInternal();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                this.logger.error("<ZoneRuntimeCoordinator> 卸载区服列表被中断", e);
            }
        }
    }

    /**
     * 启动热更：按<b>固定延迟</b>重跑加载。
     *
     * <p>为什么不是固定频率：一轮加载要读库 + 算差异 + 可能等 20 秒销毁。固定频率会让下一轮
     * 在上一轮还没结束时进来（虽然会被 {@code tryLock} 挡掉，但调度器上的队列会积压）。
     */
    void startReloadZoneScheduler(ScheduleManagement scheduleManagement, int periodS) {
        ensureInit();
        ensureNotDestroy();
        if (this.scheduledReloadZoneFuture == null) {
            this.scheduledReloadZoneFuture = scheduleManagement.register(new JobContext(new Runnable() {
                @Override
                public void run() {
                    try {
                        loadZoneListInternal(true);
                    } catch (Throwable t) {
                        // 周期任务必须吞异常：抛出去会让调度器停掉后续周期（"配置再也不刷新了"）
                        logger.error("<ZoneRuntimeCoordinator> 热更区服列表失败（后续周期继续）", t);
                    }
                }
            }, ScheduleType.WithFixedDelay, periodS, periodS, TimeUnit.SECONDS));
        }
    }

    /** 停止热更；<b>幂等</b>。 */
    void stopReloadZoneScheduler() {
        Future<?> future = this.scheduledReloadZoneFuture;
        if (future != null) {
            future.cancel(false);
            this.scheduledReloadZoneFuture = null;
        }
    }

    /** 手动加载一轮（会阻塞等锁）。 */
    void loadZoneList() {
        ensureInit();
        ensureNotDestroy();
        try {
            loadZoneListInternal(false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            this.logger.error("<ZoneRuntimeCoordinator> 加载区服列表被中断", e);
        }
    }

    /** 手动卸载全部（会阻塞等锁）。 */
    void unloadZoneList() {
        ensureInit();
        ensureNotDestroy();
        try {
            unloadZoneListInternal();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            this.logger.error("<ZoneRuntimeCoordinator> 卸载区服列表被中断", e);
        }
    }

    // ========== 加载 / 卸载 ==========

    private void loadZoneListInternal(boolean tryLock) throws InterruptedException {
        if (tryLock) {
            if (!updateLock.tryLock()) {
                // 上一轮还没跑完：跳过这一轮。排队只会让调度线程积压，而下一轮马上就来。
                return;
            }
        } else {
            updateLock.lock();
        }
        try {
            List<ZoneConfig> zoneConfigList = configSource.loadZoneConfigList(true);
            if (zoneConfigList == null) {
                throw new IllegalStateException("<ZoneRuntimeCoordinator> 配置来源返回 null（契约要求空时返回空列表）");
            }
            // 合服记录与区服配置在同一轮里读，保证快照与本次加载的配置是同一份。
            List<ZoneMergeRecord> mergeRecordList = configSource.loadZoneMergeRecordList();
            Map<Integer, Date> zoneOpenTimes = configSource.loadZoneOpenTimeMap();
            NodeDirectory nodeDirectory = configSource.loadNodeDirectory();
            // 跨进程投递需要「全量」视图：本机之外的区号/单元也必须能查到节点。
            Map<Integer, Integer> zoneIdToUnitIdAll = configSource.loadZoneIdToUnitIdMap();
            Map<Integer, Integer> unitIdToNodeId = configSource.loadUnitIdToNodeIdMap();
            LocalZoneMatcher.warnIfUnitSplitAcrossProcesses(this.logger, zoneConfigList);
            List<ZoneConfig> checked = this.localZoneMatcher.filter(zoneConfigList);
            List<ZoneResourceConfig> unitConfigList = toUnitConfigList(checked);

            // 快照先建、后动运行期对象：坏配置必须在这里失败，
            // 而不是把线上单元拆掉一半再抛（热更失败要保留上一版快照，启动期直接起不来）。
            ZoneTopologySnapshot newSnapshot = ZoneTopologySnapshot.of(
                    checked, mergeRecordList, zoneOpenTimes, nodeDirectory, zoneIdToUnitIdAll, unitIdToNodeId);
            warnIfMergeRecordsChanged(mergeRecordList);

            List<Zone> needDestroyZoneList = new ArrayList<Zone>();
            List<ZoneConfig> needInitZoneList = new ArrayList<ZoneConfig>();
            List<ZoneResource> needDestroyUnitList = new ArrayList<ZoneResource>();
            List<ZoneResourceConfig> needInitUnitList = new ArrayList<ZoneResourceConfig>();

            computeZoneDiff(checked, needDestroyZoneList, needInitZoneList);
            computeUnitDiff(needDestroyZoneList, unitConfigList, needDestroyUnitList, needInitUnitList);

            // 先销毁再创建：同一单元重建时，老对象必须先退，否则新对象会撞到旧索引
            notifyUnitsWillDestroy(needDestroyUnitList);
            destroyZones(needDestroyZoneList);
            destroyUnits(needDestroyUnitList);
            // 把"保留下来"的对象手里的配置换成最新
            swapConfigs(checked, unitConfigList);
            // 创建：先单元、后区服（区服构造时要拿到单元）
            List<ZoneResource> newUnitList = initUnits(needInitUnitList);
            initZones(needInitZoneList);
            notifyUnitsReady(newUnitList);

            // 快照在整轮成功后才替换：失败时保留上一版，避免一次连库失败把「哪些老区号能重定向」清空。
            this.snapshot = newSnapshot;
            this.lastMergeRecords = mergeRecordList;
            // 只在整轮成功后才计数：失败会打 ERROR，而「轮数不涨」本身就是调度器没在跑的信号，
            // 两者不能混在一起算。
            loadRoundCount.incrementAndGet();
        } finally {
            updateLock.unlock();
        }
    }

    private static List<ZoneResourceConfig> toUnitConfigList(List<ZoneConfig> zoneConfigList) {
        return zoneConfigList.stream()
                .map(zoneConfig -> {
                    // 契约要求：配置来源必须挂好单元（ZoneLoader 就是这么做的）。
                    // 不检查的话这里会是 NPE，而 NPE 的堆栈指不到"哪个服没挂单元"。
                    ZoneResourceConfig unit = zoneConfig.getResourceConfig();
                    if (unit == null) {
                        throw new IllegalStateException("<ZoneRuntimeCoordinator> 区服配置没有挂合服单元：zoneId="
                                + zoneConfig.getZoneId() + "（配置来源必须在返回前挂好）");
                    }
                    return unit;
                })
                .distinct()
                .collect(Collectors.toList());
    }

    private void computeZoneDiff(List<ZoneConfig> zoneConfigList,
                                 List<Zone> needDestroyZoneList,
                                 List<ZoneConfig> needInitZoneList) {
        for (ZoneConfig zoneConfig : zoneConfigList) {
            Zone running = this.zonesById.get(Integer.valueOf(zoneConfig.getZoneId()));
            if (running == null) {
                needInitZoneList.add(zoneConfig);
            } else if (!zoneConfig.isStructurallyConsistent(running.getZoneConfig())) {
                needDestroyZoneList.add(running);
                needInitZoneList.add(zoneConfig);
            }
            // 一致 → 保留老对象；swapConfigs 会把它的配置引用换成最新的
        }
        // 已启动但配置里没有的 → 关闭
        Set<Integer> configuredZoneIds = zoneConfigList.stream()
                .map(ZoneConfig::getZoneId)
                .collect(Collectors.toSet());
        for (Zone running : this.zonesById.values()) {
            if (!configuredZoneIds.contains(running.getZoneId())) {
                needDestroyZoneList.add(running);
            }
        }
        needInitZoneList.sort(Comparator.comparingInt(ZoneConfig::getZoneId));
        needDestroyZoneList.sort(Comparator.comparingInt(Zone::getZoneId));
    }

    /** 算合服单元的差异。判据与区服同构，另外多一条"该单元下的区服全要销毁时，单元也重建"。 */
    private void computeUnitDiff(List<Zone> needDestroyZoneList,
                                 List<ZoneResourceConfig> unitConfigList,
                                 List<ZoneResource> needDestroyUnitList,
                                 List<ZoneResourceConfig> needInitUnitList) {
        Set<Integer> needDestroyZoneIds = needDestroyZoneList.stream()
                .map(Zone::getZoneId)
                .collect(Collectors.toSet());
        for (ZoneResourceConfig config : unitConfigList) {
            ZoneResource running = this.unitsById.get(Integer.valueOf(config.getZoneResourceId()));
            if (running == null) {
                needInitUnitList.add(config);
            } else if (!config.isStructurallyConsistent(running.getResourceConfig())) {
                needDestroyUnitList.add(running);
                needInitUnitList.add(config);
            } else if (allZonesDestroyed(running, needDestroyZoneIds)) {
                // 单元配置没变，但下面的区服全要重建 → 单元也一起重建，避免索引指向旧单元
                needDestroyUnitList.add(running);
                needInitUnitList.add(config);
            }
        }
        Set<Integer> configuredUnitIds = unitConfigList.stream()
                .map(ZoneResourceConfig::getZoneResourceId)
                .collect(Collectors.toSet());
        for (ZoneResource running : this.unitsById.values()) {
            if (!configuredUnitIds.contains(running.getZoneResourceId())) {
                needDestroyUnitList.add(running);
            }
        }
        needInitUnitList.sort(Comparator.comparingInt(ZoneResourceConfig::getZoneResourceId));
        needDestroyUnitList.sort(Comparator.comparingInt(ZoneResource::getZoneResourceId));
    }

    private static boolean allZonesDestroyed(ZoneResource resource, Set<Integer> needDestroyZoneIds) {
        for (Integer zoneId : resource.getZoneIdList()) {
            if (!needDestroyZoneIds.contains(zoneId)) {
                return false;
            }
        }
        return true;
    }

    /** 保留对象的配置引用换成最新（结构一致才会走到这里）。 */
    private void swapConfigs(List<ZoneConfig> zoneConfigList, List<ZoneResourceConfig> unitConfigList) {
        for (ZoneResourceConfig unitConfig : unitConfigList) {
            ZoneResource running = this.unitsById.get(Integer.valueOf(unitConfig.getZoneResourceId()));
            if (running != null && running.getResourceConfig() != unitConfig) {
                running.setResourceConfig(unitConfig);
            }
        }
        for (ZoneConfig zoneConfig : zoneConfigList) {
            Zone running = this.zonesById.get(Integer.valueOf(zoneConfig.getZoneId()));
            if (running == null) {
                continue;
            }
            ZoneConfig oldConfig = running.getZoneConfig();
            if (oldConfig == zoneConfig) {
                continue;
            }
            String oldName = oldConfig.getName();
            running.setZoneConfig(zoneConfig);
            // 区名是热可变字段：改了名不能重建对象，但按名字查的索引必须跟着换 ——
            // 否则 getZone("新名") 查不到、getZone("旧名") 还能查到。
            if (!java.util.Objects.equals(oldName, zoneConfig.getName())) {
                this.zonesByName.remove(oldName, running);
                this.zonesByName.put(zoneConfig.getName(), running);
            }
        }
    }

    private List<ZoneResource> initUnits(List<ZoneResourceConfig> needInitUnitList) {
        List<ZoneResource> newUnitList = new ArrayList<ZoneResource>(needInitUnitList.size());
        for (ZoneResourceConfig config : needInitUnitList) {
            ZoneResource unit = new ZoneResource(config, this::zonesOf);
            this.unitsById.put(Integer.valueOf(unit.getZoneResourceId()), unit);
            newUnitList.add(unit);
            this.logger.info("<ZoneRuntimeCoordinator> 创建合服单元：{}", unit);
        }
        return newUnitList;
    }

    private void initZones(List<ZoneConfig> needInitZoneList) {
        List<Zone> newZoneList = new ArrayList<Zone>(needInitZoneList.size());
        for (ZoneConfig config : needInitZoneList) {
            ZoneResource unit = this.unitsById.get(Integer.valueOf(config.getZoneResourceId()));
            if (unit == null) {
                // 单元没建出来 → 这个服跳过。WARN 里带两个 id，否则没人知道少了哪个服
                this.logger.warn("<ZoneRuntimeCoordinator> 区服引用的合服单元不存在，跳过该服：zoneId={} zoneResourceId={}",
                        config.getZoneId(), config.getZoneResourceId());
                continue;
            }
            Zone zone = new Zone(config, unit);
            this.zonesById.put(Integer.valueOf(zone.getZoneId()), zone);
            this.zonesByName.put(zone.getZoneName(), zone);
            newZoneList.add(zone);
            this.logger.info("<ZoneRuntimeCoordinator> 创建区服：{}", zone);
        }
        for (Zone zone : newZoneList) {
            this.lifecycleNotifier.forward("onZoneReady", zoneSubject(zone), listener -> listener.onZoneReady(zone));
        }
    }

    /**
     * 销毁区服：<b>顺序不能换</b>。
     *
     * <p>① 全部先标记"即将关闭"（业务侧据此停止投新活）→ ② 摘索引 → ③ {@code close()} → 等关完 →
     * ④ 发 {@code onZoneDestroyed}。
     *
     * <p>摘索引必须在 {@code close()} 之前：{@code close()} 会开始踢人，踢人路径上如果还能从索引里
     * 查到"正在关"的服，就会把用户重新挂回去。通知放在最后也是同一个理由 ——
     * 监听器收到 {@code onZoneDestroyed} 时该服已经不可达。
     */
    private void destroyZones(List<Zone> needDestroyZoneList) throws InterruptedException {
        for (Zone zone : needDestroyZoneList) {
            this.logger.info("<ZoneRuntimeCoordinator> 销毁区服：{}", zone);
            zone.setWillDestroy();
        }
        for (Zone zone : needDestroyZoneList) {
            this.zonesById.remove(Integer.valueOf(zone.getZoneId()));
            this.zonesByName.remove(zone.getZoneName());
        }
        for (Zone zone : needDestroyZoneList) {
            zone.close();
        }
        awaitAllClosed(needDestroyZoneList);
        for (Zone zone : needDestroyZoneList) {
            this.lifecycleNotifier.reverse("onZoneDestroyed", zoneSubject(zone),
                    listener -> listener.onZoneDestroyed(zone));
        }
    }

    private void destroyUnits(List<ZoneResource> needDestroyUnitList) {
        for (ZoneResource unit : needDestroyUnitList) {
            this.logger.info("<ZoneRuntimeCoordinator> 销毁合服单元：{}", unit);
        }
        for (ZoneResource unit : needDestroyUnitList) {
            this.unitsById.remove(Integer.valueOf(unit.getZoneResourceId()));
        }
        for (ZoneResource unit : needDestroyUnitList) {
            unit.close();
        }
    }

    /** 轮询"关完了没有"，最多 {@value #AWAIT_DESTROY_TIMEOUT_MS} 毫秒；超时只记日志，不抛。 */
    private void awaitAllClosed(List<Zone> needDestroyZoneList) throws InterruptedException {
        if (needDestroyZoneList.isEmpty()) {
            return;
        }
        List<Integer> needDestroyZoneIds = needDestroyZoneList.stream()
                .map(Zone::getZoneId)
                .collect(Collectors.toList());
        long startNs = System.nanoTime();
        long lastLogNs = 0L;
        List<Integer> stillAlive = new ArrayList<Integer>();
        while (true) {
            long elapsedNs = System.nanoTime() - startNs;
            stillAlive.clear();
            for (Zone zone : needDestroyZoneList) {
                if (!zone.isClosed()) {
                    stillAlive.add(zone.getZoneId());
                }
            }
            if (stillAlive.isEmpty()) {
                this.logger.info("<ZoneRuntimeCoordinator> 待销毁的区服已全部关完：needDestroyZoneIds={} elapsedMs={}",
                        needDestroyZoneIds, TimeUnit.NANOSECONDS.toMillis(elapsedNs));
                return;
            }
            if (elapsedNs >= TimeUnit.MILLISECONDS.toNanos(AWAIT_DESTROY_TIMEOUT_MS)) {
                // 超时照常继续：卡在关服上比"少一次 afterDestroy 通知"更糟
                this.logger.info("<ZoneRuntimeCoordinator> 等待区服关完超时，忽略未关完的那些：needDestroyZoneIds={} stillAliveZoneIds={} elapsedMs={}",
                        needDestroyZoneIds, stillAlive, TimeUnit.NANOSECONDS.toMillis(elapsedNs));
                return;
            }
            if (lastLogNs == 0L || elapsedNs - lastLogNs > TimeUnit.MILLISECONDS.toNanos(AWAIT_LOG_INTERVAL_MS)) {
                lastLogNs = elapsedNs;
                this.logger.info("<ZoneRuntimeCoordinator> 仍有区服未关完，继续等：needDestroyZoneIds={} stillAliveZoneIds={} elapsedMs={}",
                        needDestroyZoneIds, stillAlive, TimeUnit.NANOSECONDS.toMillis(elapsedNs));
            }
            Thread.sleep(AWAIT_POLL_MS);
        }
    }

    private void unloadZoneListInternal() throws InterruptedException {
        updateLock.lock();
        try {
            List<Zone> needDestroyZoneList = new ArrayList<Zone>(this.zonesById.values());
            List<ZoneResource> needDestroyUnitList = new ArrayList<ZoneResource>(this.unitsById.values());
            notifyUnitsWillDestroy(needDestroyUnitList);
            destroyZones(needDestroyZoneList);
            destroyUnits(needDestroyUnitList);
            this.snapshot = ZoneTopologySnapshot.empty();
        } finally {
            updateLock.unlock();
        }
    }

    private void notifyUnitsWillDestroy(List<ZoneResource> needDestroyUnitList) {
        for (ZoneResource unit : needDestroyUnitList) {
            this.lifecycleNotifier.reverse("onUnitWillDestroy", unitSubject(unit),
                    listener -> listener.onUnitWillDestroy(unit));
        }
    }

    private void notifyUnitsReady(List<ZoneResource> newUnitList) {
        for (ZoneResource unit : newUnitList) {
            this.lifecycleNotifier.forward("onUnitReady", unitSubject(unit), listener -> listener.onUnitReady(unit));
        }
    }

    /**
     * 合服记录变化时打一条告警：它会让受影响的合服单元整体重建（在线玩家被踢）。
     *
     * <p><b>为什么只在「变化」时打</b>：这是每 60 秒一次的加载，每轮都打会刷屏；而首次加载
     * （{@code lastMergeRecords == null}）本来就在创建对象，不存在「重建踢人」。
     *
     * <p><b>为什么值得一条 WARN</b>：触发这件事的动作（插 / 删 / 改 {@code ZoneMergeRecord} 一行）
     * 与后果（整个单元重建）看起来毫不相关，日志里默认只有「配置变了、重建」，定位不到原因。
     */
    private void warnIfMergeRecordsChanged(List<ZoneMergeRecord> mergeRecordList) {
        ZoneMergeRecordDiff diff = ZoneMergeRecordDiff.between(this.lastMergeRecords, mergeRecordList);
        this.lastMergeRecordDiff = diff;
        if (!diff.isChanged()) {
            return;
        }
        this.logger.warn("<ZoneRuntimeCoordinator> 合服记录发生变化：本轮热更会重建受影响的合服单元"
                        + "（其下所有区服会被踢下线）。affectedZoneResourceIds={} "
                        + "处置：计划内合服请安排在维护窗口；只是补统计记录也请停机改。",
                diff.affectedTargetResourceIds());
        this.lifecycleNotifier.forward("onMergeRecordsChanged", "mergeRecords",
                listener -> listener.onMergeRecordsChanged(diff, mergeRecordList));
    }

    // ========== 查询 ==========

    Zone getZone(Integer zoneId) {
        ensureInit();
        return zoneId == null ? null : this.zonesById.get(zoneId);
    }

    Zone getZone(String zoneName) {
        ensureInit();
        return zoneName == null ? null : this.zonesByName.get(zoneName);
    }

    List<Zone> getZoneList() {
        ensureInit();
        return Collections.unmodifiableList(new ArrayList<Zone>(this.zonesById.values()));
    }

    List<Zone> getZoneList(List<Integer> zoneIdList) {
        ensureInit();
        return zonesOf(zoneIdList);
    }

    List<Integer> getZoneIdList() {
        ensureInit();
        return new ArrayList<Integer>(this.zonesById.keySet());
    }

    Set<String> getZoneNameSet() {
        ensureInit();
        return Collections.unmodifiableSet(new HashSet<String>(this.zonesByName.keySet()));
    }

    ZoneResource getZoneResource(Integer zoneResourceId) {
        ensureInit();
        return zoneResourceId == null ? null : this.unitsById.get(zoneResourceId);
    }

    List<ZoneResource> getZoneResourceList() {
        ensureInit();
        return Collections.unmodifiableList(new ArrayList<ZoneResource>(this.unitsById.values()));
    }

    List<Integer> getZoneResourceIdList() {
        ensureInit();
        return new ArrayList<Integer>(this.unitsById.keySet());
    }

    /** 按 zoneId 列表取活着的区服（顺序与入参一致，找不到的跳过）。 */
    List<Zone> zonesOf(List<Integer> zoneIds) {
        if (zoneIds == null || zoneIds.isEmpty()) {
            return Collections.emptyList();
        }
        List<Zone> result = new ArrayList<Zone>(zoneIds.size());
        for (Integer zoneId : zoneIds) {
            Zone zone = zoneId == null ? null : this.zonesById.get(zoneId);
            if (zone != null) {
                result.add(zone);
            }
        }
        return result;
    }

    private static String zoneSubject(Zone zone) {
        return "zoneId=" + zone.getZoneId() + " zoneName=" + zone.getZoneName();
    }

    private static String unitSubject(ZoneResource unit) {
        return "zoneResourceId=" + unit.getZoneResourceId();
    }

    private void ensureInit() {
        if (!hasInited.get()) {
            throw new IllegalStateException("<ZoneRuntimeCoordinator> 尚未初始化：先调 init()（由 ZoneManager.init() 经 ZoneService 驱动）");
        }
    }

    private void ensureNotDestroy() {
        if (hasDestroyed.get()) {
            throw new IllegalStateException("<ZoneRuntimeCoordinator> 已销毁，不能再加载");
        }
    }
}
