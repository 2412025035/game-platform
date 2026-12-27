package com.zyd.game.gameserver.zone.placement;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * <b>按合服单元的排空协调器</b>（Stop-Flush-Fence-Load 的前两步：Stop + Flush）。
 *
 * <p><b>它做什么</b>：每次 {@link #tick(PlacementSnapshot, long)} 读归属快照，对本机持有的单元：
 * <ul>
 *   <li>{@code DRAINING}：踢掉该单元在线用户 → 等他们走完 → 刷库 → 上报 {@code FLUSHED}；</li>
 *   <li>{@code FENCED}：立刻踢人并停止（<b>不刷库</b>：新主会从最后一份持久状态加载，
 *       旧主再刷就是拿旧数据覆盖新主）；</li>
 *   <li>{@code ACTIVE}：清掉旧的排空状态（切换被取消时回到正常）。</li>
 * </ul>
 *
 * <p><b>为什么踢人而不是直接调内部保存</b>：正常下线路径（{@code handleUserRelate} → 登出事件 →
 * 保存）是唯一被完整测过的保存链；绕过它直接调 DAO 会漏掉在线记录、审计与对象回收。
 * 所以这里只负责「把人踢下线」，保存交给现有链路。
 *
 * <p><b>超时为什么是失败而不是强行上报</b>：用户没走完就报 {@code FLUSHED}，等于告诉控制面
 * 「可以切了」，而旧主上还有活会话在写 —— 正是要避免的双写。超时后保持 {@code FAILED}、
 * 闸门继续拒绝新业务，由运维决定强切（强切接受丢未刷数据）。
 *
 * <p><b>并发</b>：{@link #tick} 由单线程调度调用；内部 {@link ReentrantLock} 只用于保护状态表
 * 与「同时被观测线程读」的窗口。不使用 {@code synchronized}（模块约定）。
 */
public final class DrainCoordinator {

    /** 一个本地单元的运行期视图。 */
    public interface UnitView {

        /** 当前在线人数（只读快照）。 */
        int onlineUsers();

        /** 把该单元所有在线用户踢下线（可重复调用；已下线的不会再算）。 */
        void evictAll(String prompt);
    }

    /** 单元视图的查找口；返回 {@code null} = 该单元当前不在本机加载。 */
    public interface UnitViews {
        UnitView viewOf(int unitId);
    }

    /**
     * 按单元刷库动作：只刷 {@code unitId} 的待落库内容，失败要抛
     * （调用方据此保持 {@code FAILED}，不上报 FLUSHED）。
     */
    public interface FlushAction {
        void flush(int unitId) throws Exception;
    }

    /**
     * 交接动作：刷库（FLUSHED）之后、切 epoch 之前调用。
     * <p>
     * 生产实现关闭该单元的本地资源并按归属域关闭它名下 actor；用例可传空实现。
     * <b>顺序铁律</b>：必须在刷库之后 —— 先关 actor 再刷库拿不到内存状态，等于丢数据。
     */
    public interface HandoverAction {
        void handover(int unitId);
    }

    /** 事件出口（生产接日志；用例收集）。 */
    public interface EventSink {
        void event(boolean warning, String message);
    }

    /**
     * 本地自裁动作：交接完成后立刻标记「本机不再持有该单元」，不等下一轮归属快照。
     *
     * <p>生产实现是 {@code PlacementRuntime::fenceLocally}；用例可传空实现。
     * <b>为什么在交接之后</b>：交接关掉了该单元的本地资源与 actor，此后本机不该再放行任何新写/新登录。
     */
    public interface LocalFenceAction {
        void fence(int unitId, int ownerNodeId, long ownerEpoch);
    }

    /** 排空参数。 */
    public record Config(long evictTimeoutMs, String prompt) {

        public Config {
            if (evictTimeoutMs <= 0) {
                throw new IllegalArgumentException("evictTimeoutMs 必须为正：" + evictTimeoutMs);
            }
            if (prompt == null || prompt.isBlank()) {
                throw new IllegalArgumentException("prompt 不能为空（会原样发给客户端）");
            }
        }

        public static Config defaults() {
            return new Config(10_000L, "服务器迁移，请稍后重新登录");
        }
    }

    /** 一个单元的排空阶段（观测/用例用）。 */
    public enum Phase {
        DRAINING,
        FLUSHED,
        FAILED,
        FENCED
    }

    private static final class DrainState {

        private final long ownerEpoch;

        private final long deadlineMs;

        private Phase phase;

        private DrainState(long ownerEpoch, long deadlineMs, Phase phase) {
            this.ownerEpoch = ownerEpoch;
            this.deadlineMs = deadlineMs;
            this.phase = phase;
        }
    }

    private final int localNodeId;

    private final UnitViews units;

    private final FlushAction flush;

    private final HandoverAction handover;

    private final LocalFenceAction localFence;

    private final PlacementLeaseWriter writer;

    private final PlacementStats stats;

    private final Config config;

    private final LongSupplier clockMs;

    private final EventSink events;

    private final ReentrantLock lock = new ReentrantLock();

    private final Map<Integer, DrainState> states = new HashMap<>();

    private Set<Integer> lastLocalUnits = Set.of();

    public DrainCoordinator(int localNodeId, UnitViews units, FlushAction flush, PlacementLeaseWriter writer,
                            PlacementStats stats, Config config, LongSupplier clockMs, EventSink events) {
        this(localNodeId, units, flush, writer, stats, config, clockMs, events, unitId -> { });
    }

    /**
     * 带交接动作的构造器。交接在 {@code reportFlushed} 之后调用（见 {@link HandoverAction}）。
     */
    public DrainCoordinator(int localNodeId, UnitViews units, FlushAction flush, PlacementLeaseWriter writer,
                            PlacementStats stats, Config config, LongSupplier clockMs, EventSink events,
                            HandoverAction handover) {
        this(localNodeId, units, flush, writer, stats, config, clockMs, events, handover,
                (unitId, ownerNodeId, ownerEpoch) -> { });
    }

    /**
     * 带交接与本地自裁的构造器。顺序固定：上报 {@code FLUSHED} → 交接 → 本地自裁。
     *
     * <p><b>为什么自裁在最后</b>：交接要先把本地资源和 actor 关掉；自裁只影响新请求的判定。
     * 反过来（先自裁）也不会错，但「关完再宣布」让日志顺序与事实一致。
     */
    public DrainCoordinator(int localNodeId, UnitViews units, FlushAction flush, PlacementLeaseWriter writer,
                            PlacementStats stats, Config config, LongSupplier clockMs, EventSink events,
                            HandoverAction handover, LocalFenceAction localFence) {
        this.localNodeId = localNodeId;
        this.units = Objects.requireNonNull(units, "units");
        this.flush = Objects.requireNonNull(flush, "flush");
        this.handover = Objects.requireNonNull(handover, "handover");
        this.localFence = Objects.requireNonNull(localFence, "localFence");
        this.writer = Objects.requireNonNull(writer, "writer");
        this.stats = Objects.requireNonNull(stats, "stats");
        this.config = Objects.requireNonNull(config, "config");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.events = Objects.requireNonNull(events, "events");
    }

    /**
     * 跑一轮。
     *
     * @return {@code true} = 本机持有的单元集合变了，调用方应触发一次区服重新加载
     *         （新主加载、旧主卸载都靠它，不能等 60 秒热更）
     */
    public boolean tick(PlacementSnapshot snapshot, long nowMs) {
        lock.lock();
        try {
            Set<Integer> localUnits = new HashSet<>();
            for (UnitPlacement placement : snapshot.units().values()) {
                if (placement.ownerNodeId() != localNodeId) {
                    forget(placement.unitId());
                    continue;
                }
                switch (placement.state()) {
                    case DRAINING:
                        localUnits.add(Integer.valueOf(placement.unitId()));
                        drain(placement, nowMs);
                        break;
                    case FENCED:
                        fence(placement);
                        break;
                    case ACTIVE:
                    case FLUSHED:
                        localUnits.add(Integer.valueOf(placement.unitId()));
                        if (placement.state() == PlacementState.ACTIVE) {
                            forget(placement.unitId());
                        }
                        break;
                    case UNKNOWN:
                    default:
                        break;
                }
            }
            boolean changed = !localUnits.equals(lastLocalUnits);
            lastLocalUnits = localUnits;
            return changed;
        } finally {
            lock.unlock();
        }
    }

    /** 当前各单元的排空阶段（副本；观测/用例用）。 */
    public Map<Integer, Phase> phases() {
        lock.lock();
        try {
            Map<Integer, Phase> result = new HashMap<>();
            for (Map.Entry<Integer, DrainState> entry : states.entrySet()) {
                result.put(entry.getKey(), entry.getValue().phase);
            }
            return Collections.unmodifiableMap(result);
        } finally {
            lock.unlock();
        }
    }

    private void drain(UnitPlacement placement, long nowMs) {
        int unitId = placement.unitId();
        DrainState state = states.get(Integer.valueOf(unitId));
        if (state == null) {
            UnitView view = units.viewOf(unitId);
            if (view == null) {
                // 单元没在本机加载 = 没有在线用户/内存态可排空；直接上报 FLUSHED。
                reportFlushed(unitId, placement.ownerEpoch(), nowMs);
                return;
            }
            int online = view.onlineUsers();
            states.put(Integer.valueOf(unitId), new DrainState(placement.ownerEpoch(),
                    nowMs + config.evictTimeoutMs(), Phase.DRAINING));
            stats.markDrainStarted();
            events.event(false, "<Drain> 开始排空 unit=" + unitId + " epoch=" + placement.ownerEpoch()
                    + " online=" + online + "（已停止新登录/新写，开始踢人）");
            view.evictAll(config.prompt());
            stats.addEvictedUsers(online);
            return;
        }
        if (state.phase == Phase.FLUSHED || state.phase == Phase.FAILED || state.phase == Phase.FENCED) {
            return;
        }
        UnitView view = units.viewOf(unitId);
        int online = view == null ? 0 : view.onlineUsers();
        if (online > 0) {
            if (nowMs >= state.deadlineMs) {
                state.phase = Phase.FAILED;
                stats.markDrainTimedOut();
                stats.markDrainFailed();
                events.event(true, "<Drain> 排空超时 unit=" + unitId + " epoch=" + state.ownerEpoch
                        + " online=" + online + "：不报 FLUSHED（旧主还有活会话，切走会双写）");
                return;
            }
            view.evictAll(config.prompt());
            return;
        }
        // 人已走完：只刷该单元 + 上报（M1 按单元排空；不得为其他单元触发全服刷库）。
        try {
            flush.flush(unitId);
        } catch (Exception e) {
            state.phase = Phase.FAILED;
            stats.markDrainFailed();
            events.event(true, "<Drain> 刷库失败 unit=" + unitId + " epoch=" + state.ownerEpoch
                    + "：不报 FLUSHED（" + e.getMessage() + "）");
            return;
        }
        boolean flushed = reportFlushed(unitId, state.ownerEpoch, nowMs);
        if (!flushed) {
            // 0 行 = 代次/状态已被别人改掉（有人先切了或已上报过），状态已置 FAILED。
            // 严格口径：既然没真的记到 FLUSHED，就不交接、也不自裁 —— 别人的代次由别人负责。
            return;
        }
        // FLUSHED 之后、切 epoch 之前交接：关闭本地资源并按归属域关闭 actor。
        // 失败只记 WARN（此时 FLUSHED 已上报，控制面会继续切主；这里不把排空打成 FAILED）。
        try {
            handover.handover(unitId);
        } catch (RuntimeException e) {
            events.event(true, "<Drain> 交接失败 unit=" + unitId + " epoch=" + state.ownerEpoch
                    + "：" + e.getMessage());
        }
        // 交接之后立刻本地自裁：控制面马上会把 owner 切走，而本机快照还有一轮是旧的。
        // 不做这一步，旧快照会在最长一个刷新间隔内继续放行写与登录（§3.2.4 ④ 第 4 步）。
        try {
            localFence.fence(unitId, localNodeId, state.ownerEpoch);
        } catch (RuntimeException e) {
            events.event(true, "<Drain> 本地自裁失败 unit=" + unitId + " epoch=" + state.ownerEpoch
                    + "：" + e.getMessage() + "（快照刷新前仍可能放行，需尽快重载）");
        }
    }

    /**
     * 上报 {@code FLUSHED}。
     *
     * @return {@code true} = 真的把该单元按本代次记成了 FLUSHED（调用方可以继续交接）；
     *         {@code false} = 影响 0 行，代次/状态已被别人改掉，本次置 FAILED，<b>调用方不得交接</b>。
     *         <p>为什么用返回值而不是靠读 {@code phases()} 判断：调用方要的是「这一次上报有没有生效」，
     *         而相位是共享状态，下一次 tick 或别的线程都可能改它。把结论直接从这一步返回，
     *         「没生效就不交接」这条就写在需要的那个位置，不会有第二条判断路径。
     */
    private boolean reportFlushed(int unitId, long epoch, long nowMs) {
        boolean updated = writer.markFlushed(unitId, epoch);
        DrainState state = states.get(Integer.valueOf(unitId));
        if (!updated) {
            if (state != null) {
                state.phase = Phase.FAILED;
            } else {
                states.put(Integer.valueOf(unitId), new DrainState(epoch, nowMs, Phase.FAILED));
            }
            stats.markDrainFailed();
            events.event(true, "<Drain> 上报 FLUSHED 影响 0 行 unit=" + unitId + " epoch=" + epoch
                    + "：代次/状态已变（有人先切了或已上报过），不再重试，也不交接");
            return false;
        }
        if (state == null) {
            states.put(Integer.valueOf(unitId), new DrainState(epoch, nowMs, Phase.FLUSHED));
        } else {
            state.phase = Phase.FLUSHED;
        }
        stats.markDrainFlushed();
        events.event(false, "<Drain> 已刷完并上报 FLUSHED unit=" + unitId + " epoch=" + epoch);
        return true;
    }

    private void fence(UnitPlacement placement) {
        int unitId = placement.unitId();
        DrainState existing = states.get(Integer.valueOf(unitId));
        if (existing != null && existing.phase == Phase.FENCED) {
            return;
        }
        UnitView view = units.viewOf(unitId);
        int online = view == null ? 0 : view.onlineUsers();
        if (view != null) {
            // FENCED 不刷库：新主会从最后一份持久状态加载，旧主再刷就是旧数据覆盖新主。
            view.evictAll(config.prompt());
        }
        stats.addEvictedUsers(online);
        stats.markDrainFenced();
        states.put(Integer.valueOf(unitId), new DrainState(placement.ownerEpoch(),
                clockMs.getAsLong(), Phase.FENCED));
        events.event(true, "<Drain> 已失权 FENCED unit=" + unitId + " epoch=" + placement.ownerEpoch()
                + " online=" + online + "：踢人但不刷库（新主接管）");
    }

    private void forget(int unitId) {
        DrainState removed = states.remove(Integer.valueOf(unitId));
        if (removed != null && (removed.phase == Phase.DRAINING || removed.phase == Phase.FLUSHED)) {
            events.event(false, "<Drain> 单元不再由本机持有，丢弃排空状态 unit=" + unitId
                    + " phase=" + removed.phase + "（切换完成或取消）");
        }
    }
}
