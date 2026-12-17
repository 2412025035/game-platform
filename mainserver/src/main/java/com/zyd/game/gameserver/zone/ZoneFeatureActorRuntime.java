package com.zyd.game.gameserver.zone;

import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;

import com.zyd.game.actor.ActorKey;
import com.zyd.game.actor.ActorLane;
import com.zyd.game.actor.ActorScope;
import com.zyd.game.actor.ActorTypeEntry;
import com.zyd.game.risk.Feature;

/**
 * <b>服级功能的 Actor 入口</b>：<b>一个 {@code (unitId, feature)} 一个 actor</b>，
 * 同一功能内严格串行、不同功能之间并行。
 *
 * <h2>为什么必须按 feature 拆，而不是一个单元一条队列</h2>
 * 世界 Boss 的一次结算可能要跑几百毫秒；如果公会、拍卖行、排行榜都和它挤在
 * {@code zone:<unitId>} 这一条队列里，那么「世界 Boss 在算」期间全服所有功能一起卡住。
 * 这不是理论问题：合服后一个单元覆盖多个原始区，在线人数翻倍，串行队列的排队长度也翻倍。
 * 所以 actor 的身份是 {@code (unitId, feature)}，{@code feature} 不能为空 ——
 * 空 feature 就等于退回「全服一条队列」。
 *
 * <h2>为什么细粒度高频实体不该走这里</h2>
 * 本类是「<b>服级</b>功能」的隔离粒度（世界 Boss、排行榜、拍卖行）。单个公会、单个玩家这类
 * 高频实体应当用独立实体 actor（{@code entity:<type>:<entityId>}）——
 * 把 500 个公会塞进 {@code zone:70:guild} 一条队列，等于把「按功能隔离」又退化成「按功能串行」。
 *
 * <h2>为什么非法参数抛异常而不是返回 {@code false}</h2>
 * {@code false} 的含义是「邮箱满 / runtime 已关闭」这类<b>可重试</b>状态，调用方会回落或稍后重投。
 * 而空 feature、{@code unitId <= 0} 是<b>代码写错了</b>：如果也返回 {@code false}，
 * 这些调用会被当成「忙」重试或丢弃，症状是「功能偶发不生效」，而根因（拼错的 feature）永远不出现。
 * 所以参数错误直接抛 {@link IllegalArgumentException}；只有真正的拒绝才返回 {@code false}。
 *
 * <h2>失败形态</h2>
 * {@code submit*} 在「邮箱满 / runtime 已关闭 / 邮箱持续被回收」时同步抛
 * {@link RejectedExecutionException}，本类折成 {@code false}，由调用方显式处理
 * （关键状态变更不要静默丢弃）。
 *
 * <p><b>并发</b>：入口本身无状态（actor 由框架管理），可从任意线程提交。
 */
public final class ZoneFeatureActorRuntime extends ActorTypeEntry {

    /** actorType：决定入口类、lane 与生命周期。 */
    public static final String MODULE = "zone_feature";

    private static final AtomicReference<ZoneFeatureActorRuntime> INSTANCE = new AtomicReference<ZoneFeatureActorRuntime>();

    /** 关闭标记：{@link #close()} 之后新提交直接拒绝，不再依赖框架的拒绝异常。 */
    private volatile boolean closed;

    private ZoneFeatureActorRuntime() {
        // 不声明 cap：区服功能共享 NORMAL lane 窗口。
        super(MODULE, ActorLane.NORMAL);
    }

    /**
     * 取入口（首次访问时登记）。
     *
     * <p><b>为什么懒加载</b>：构造器会登记模块并读 actor 运行配置。写成静态字段会在
     * 「谁第一次引用这个类」时就触发配置读取 —— 用例一引用就要求引擎已初始化。
     */
    public static ZoneFeatureActorRuntime instance() {
        ZoneFeatureActorRuntime local = INSTANCE.get();
        if (local != null) {
            return local;
        }
        ZoneFeatureActorRuntime created = new ZoneFeatureActorRuntime();
        // 并发首次访问时可能有两个实例；登记对同一个类幂等，留下哪个都一样。
        return INSTANCE.compareAndExchange(null, created) == null ? created : INSTANCE.get();
    }

    /**
     * 该功能在该单元上的 actor key（{@code ms_zone_feature:<feature>:<unitId>}）。
     *
     * @throws IllegalArgumentException {@code unitId <= 0}、feature 为空、或 feature 含 {@code ':'}
     */
    public static ActorKey keyOf(int unitId, String feature) {
        if (unitId <= 0) {
            throw new IllegalArgumentException("<ZoneFeatureActorRuntime> unitId 必须为正：" + unitId
                    + "（0/负数不是合服单元；硬塞进去会让所有非法调用挤到同一个 actor）");
        }
        if (feature == null || feature.isBlank()) {
            throw new IllegalArgumentException("<ZoneFeatureActorRuntime> feature 不能为空：unitId=" + unitId
                    + "。空 feature 等于把全服所有功能塞进一条队列 —— 世界 Boss 会阻塞公会与拍卖行");
        }
        if (feature.indexOf(':') >= 0) {
            throw new IllegalArgumentException("<ZoneFeatureActorRuntime> feature 不能含 ':'：'" + feature
                    + "'（':' 是 actor key 的分隔符，含它会让 key 被切成另一组段）");
        }
        return ActorKey.of(MODULE, feature, unitId);
    }

    /**
     * 提交一个任务（关服时必须消费，不可静默丢弃）。
     *
     * @return 是否被接受；{@code false} 时调用方必须显式处理（重试 / 记录 / 中止流程），不能当成成功
     * @throws IllegalArgumentException 参数非法（见 {@link #keyOf}）、task 为 {@code null}
     */
    public boolean submit(int unitId, String feature, Runnable task) {
        ActorKey key = keyOf(unitId, feature);
        Objects.requireNonNull(task, "<ZoneFeatureActorRuntime> task 不能为 null");
        if (closed) {
            return false;
        }
        try {
            submit(key, task);
            return true;
        } catch (RejectedExecutionException e) {
            // 邮箱满 / runtime 已关闭：交给调用方决定回落或放弃（这里不重试、不直跑）。
            return false;
        }
    }

    /**
     * 生命周期钩子：拒绝后续提交并关闭本模块的 actor。
     *
     * <p><b>不可逆</b>：关闭之后 actor runtime 不会重新拉起（与进程退出语义一致），
     * 所以只在引擎关闭链上调用。调用之后 {@code submit*} 一律返回 {@code false}，
     * 调用方看到 {@code false} 就知道「这次没送出去」，而不是等着一个永远不执行的 actor。
     */
    public void close() {
        closed = true;
        shutdownType();
    }

    /**
     * 区服功能的归属域 = 它所属的合服单元。切主时 {@code closeScope("unit", unitId)}
     * 会连同这些功能 actor 一起关闭。
     */
    @Override
    protected ActorScope scopeOf(ActorKey actorKey) {
        return new ActorScope("unit", actorKey.id());
    }

    /** 是否已关闭（诊断用）。 */
    public boolean isClosed() {
        return closed;
    }

    @Override
    public String toString() {
        return "ZoneFeatureActorRuntime[module=" + MODULE + ", closed=" + closed + ']';
    }
}
