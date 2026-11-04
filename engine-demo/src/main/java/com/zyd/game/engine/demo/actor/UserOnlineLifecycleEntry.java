package com.zyd.game.engine.demo.actor;

import java.util.Objects;

import com.zyd.game.actor.ActorKey;
import com.zyd.game.actor.ActorLifecyclePolicy;
import com.zyd.game.actor.ActorSubjectOfflinePolicy;
import com.zyd.game.actor.ModuleActorEntry;

/**
 * <b>示例：用户维度的 actor 在用户在线时不回收、离线后回收。</b>
 *
 * <p>
 * 这是业务侧入口类要写的那两处覆写的最小完整形状。抄进游戏服时只需要换掉
 * {@link UserOnlineQuery} 的实现（换成自己的会话表 / 心跳时间戳），其余不动。
 *
 * <h2>它解决的需求</h2>
 * "用户在线时，用户维度的 Actor 不希望被回收；服务器维度的 Actor 按自己的规则回收。"
 * 框架本身<b>不认识"维度"</b>，也不维护在线表（那套机制 2026-09-24 被整体移除，
 * 见 {@code actor-stateful-design.md} §25.7），所以维度判断与在线判断都落在这一处。
 *
 * <h2>为什么必须自己判断，而不能从 actorId 推断</h2>
 * {@code ActorKey} = {@code module:type:id}，其中 {@code type} 是<b>业务类型</b>
 * （{@code user} / {@code team} / {@code prop}），不是维度。更关键的是
 * <b>同 module 同 type、只有 id 语义不同</b>：{@code A:prop:123} 是"用户 123 的属性"、
 * {@code A:prop:0} 是"全服属性"—— 这种情况从字符串段根本推不出来。所以维度由业务<b>声明</b>，
 * 而声明的位置就是 {@link #mailboxLifecyclePolicyOf(ActorKey)} 里的分支。
 *
 * <h2>两个会静默失效的坑（都不报错，只能靠接线时注意）</h2>
 * <ol>
 *   <li><b>{@code actorKey.id()} 必须是主体 id（userId）</b>。若某个 actor 的 id 是别的语义
 *       （自增序号、会话号），把它接到本策略上会让 {@link #isSubjectRecyclable(long)} 永远返回
 *       false → <b>永不回收</b>，表现是"内存只涨不降"。所以本类对"id 不是主体的"那些 actor
 *       走 {@link ActorLifecyclePolicy#ALWAYS_ALIVE} 分支，而不是一律套用。</li>
 *   <li><b>不要只靠档位默认 {@code IDLE_*} 来实现这个需求</b>。{@code IDLE_*} 是"空闲多久就回收"，
 *       <b>完全不看在线状态</b> —— 在线用户 5 分钟没消息照样被回收。
 *       （框架自己的 {@code SessionRequestLane} 就用 {@code IDLE_30_MIN}，因为它是<b>无状态</b>通道；
 *       有状态的用户 actor 不能照抄。）</li>
 * </ol>
 *
 * <h2>判据的三条约束（来自 {@link ActorSubjectOfflinePolicy} 的类注释）</h2>
 * <ol>
 *   <li>必须<b>非阻塞本地查询</b>：它在共享回收线程上同步执行，查库/RPC 会拖住所有档位的回收；</li>
 *   <li>判据是"<b>主体</b>能不能回收"，不是"这个 actor 自己是否存活"（用户本身也是 actor）；</li>
 *   <li>返回 true 只是"<b>允许</b>回收"，不是"立刻消失"（邮箱忙会延后，有状态 actor 还要先 passivation）。</li>
 * </ol>
 *
 * <h2>并发与生命周期</h2>
 * 入口类由业务在启动期创建一次（构造器会登记模块并申请并发额度，见 {@link ModuleActorEntry}），
 * 之后只读：{@link #onlineQuery} 是 final。{@code mailboxLifecyclePolicyOf} 会被<b>回收扫描</b>调用，
 * 每扫到一个 actor 建一个策略实例（一次分配、之后只读，见 {@link ActorSubjectOfflinePolicy} 的说明）。
 */
public final class UserOnlineLifecycleEntry extends ModuleActorEntry {

    /** 本示例模块名（actorId 第一段）。真实业务用它自己的模块名。 */
    public static final String MODULE = "demo_user_online";

    /** 用户维度 actor 的 {@code type} 段。 */
    public static final String TYPE_USER = "user";

    /**
     * "全服对象"的固定 id。
     * <p>
     * 它演示"同 module 同 type、只有 id 语义不同"那一类：id 为 0 表示挂在整个服务器上，
     * 不该跟着某个用户离线而被回收。真实业务里这类 id 的取值由自己约定。
     */
    public static final long SERVER_OWNER_ID = 0L;

    /**
     * 模块并发额度。
     * <p>
     * 示例里写死一个小数字：额度是"这个模块同时能干多少活"的声明，示例不该被
     * {@code actor_runtime.xml} 的调参影响。真实业务若要按模块配置额度，传
     * {@link ModuleActorEntry#MODULE_PERMIT_FROM_CONFIG} 并在 {@code <Module name="..."/>} 里写值。
     */
    private static final int MODULE_PERMIT = 8;

    private final UserOnlineQuery onlineQuery;

    /**
     * @param onlineQuery "用户是否在线"的取数口（<b>必须非阻塞本地查询</b>，见 {@link UserOnlineQuery}）
     */
    public UserOnlineLifecycleEntry(UserOnlineQuery onlineQuery) {
        super(MODULE, MODULE_PERMIT);
        this.onlineQuery = Objects.requireNonNull(onlineQuery, "onlineQuery");
    }

    /**
     * 按 actor 决定回收策略 —— <b>维度控制与判据接线都在这一处</b>。
     * <p>
     * 分支的含义：
     * <ul>
     *   <li>非 {@code user} 类型（例如全服配置、静态表）→ {@link ActorLifecyclePolicy#ALWAYS_ALIVE}：常驻；</li>
     *   <li>{@code user} 类型但 id 是全服所有者 → 同样常驻（它不挂在某个用户身上）；</li>
     *   <li>其余 {@code user} 类型 → {@link ActorSubjectOfflinePolicy}：<b>只看主体在线状态</b>，
     *       不看"这个 actor 多久没活动"（在线用户可能长时间沉默）。</li>
     * </ul>
     * 返回 {@code null} 的语义是"我不表态、交给档位默认"，本类<b>不</b>用那个分支：
     * 示例要演示的是"显式表态"，否则读者会以为默认值就是安全的那一档。
     */
    @Override
    protected ActorLifecyclePolicy mailboxLifecyclePolicyOf(ActorKey actorKey) {
        if (!TYPE_USER.equals(actorKey.type()) || actorKey.id() == SERVER_OWNER_ID) {
            return ActorLifecyclePolicy.ALWAYS_ALIVE;
        }
        return ActorSubjectOfflinePolicy.of("user-online", actorKey.id(), this::isSubjectRecyclable);
    }

    /**
     * 主体（用户）现在能不能被回收：<b>在线就不能</b>。
     * <p>
     * 这里刻意<b>不</b>写"离线超过 N 分钟才回收"的缓冲期 —— 需求是"在线不回收"，
     * 缓冲期属于业务策略（例如"断线重连窗口 5 分钟"），要的话在 {@link UserOnlineQuery}
     * 的实现里表达（{@code offlineDuration(userId) >= 5min}），而不是在这里再加一层计时。
     *
     * @param subjectId 该 actor 绑定的主体 id（= {@code actorKey.id()}）
     * @return true = 允许回收；在线时返回 false
     */
    @Override
    protected boolean isSubjectRecyclable(long subjectId) {
        return !onlineQuery.isOnline(subjectId);
    }

    /** 用户维度 actor 的 key（示例用；真实业务有自己的 key 工厂）。 */
    public static ActorKey userKey(long userId) {
        return ActorKey.of(MODULE, TYPE_USER, userId);
    }

    /** 非用户维度 actor 的 key（示例用）。 */
    public static ActorKey serverKey(String type) {
        return ActorKey.of(MODULE, type, SERVER_OWNER_ID);
    }
}
