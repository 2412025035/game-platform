package com.zyd.game.gameserver.user;

import com.zyd.game.actor.ActorKey;
import com.zyd.game.actor.ActorLane;
import com.zyd.game.actor.ActorScope;
import com.zyd.game.actor.ActorTypeEntry;
import com.zyd.game.gameserver.zone.ZoneService;

import java.util.OptionalInt;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * <b>用户 Actor 入口（actor 模式）</b>：<b>一个 userId 一个 actor</b>，同一个用户的任务严格串行，
 * 不同用户之间并行 —— 这就是「不要挤在一条通道上」的落地方式。
 *
 * <p><b>为什么按 userId 而不是 sessionIdKey</b>：会话会被回收复用、一个用户可能换会话重连，
 * 而「同一个用户的状态只能由一个执行点改」是业务约束。按会话分 actor 时，重连会换到另一个 actor，
 * 旧 actor 里还没跑完的任务与新会话的任务就可能并发改同一个 {@code User} ——
 * 这正是仓库文档里那句「会话串行 ≠ 用户串行」。
 *
 * <p><b>actor 的 key</b>：{@code ActorKey.of(module, type, userId)}。module 决定入口类与并发额度，
 * type 只是可读的段名（框架按 {@code getClass()} 校验「一个 module 只能有一个入口类」）。
 *
 * <p><b>失败形态</b>：{@code submit*} 在「邮箱满 / runtime 已关闭 / 邮箱持续被回收」时同步抛
 * {@link RejectedExecutionException}。本类把它折成 {@code false}，由调用方（{@link UserSerialDispatch}）
 * 决定回落到会话 lane 还是放弃 —— 不在这里静默吞掉，也不在这里重试。
 *
 * <p><b>并发</b>：入口本身无状态（actor 由框架管理）；可从任意线程提交。
 */
final class UserActorRuntime extends ActorTypeEntry implements UserSerialExecutor {

    /** actorType：决定入口类、lane 与生命周期。 */
    static final String MODULE = "user";

    /** variant 段：用户 actor 不需要分区，固定 {@code main}。 */
    private static final String TYPE = "main";

    private static final AtomicReference<UserActorRuntime> INSTANCE = new AtomicReference<>();

    private UserActorRuntime() {
        // 不声明 cap：用户是 NORMAL lane 的主体业务，应能用满 lane 窗口。
        super(MODULE, ActorLane.NORMAL);
    }

    /**
     * 取入口（首次访问时登记）。
     *
     * <p><b>为什么是懒加载</b>：构造器会去读 actor 运行配置。写成静态字段会在「谁第一次引用这个类」
     * 时就触发配置读取 —— 用例一引用就要求引擎已初始化（{@code UserManager} 踩过这个坑）。
     */
    static UserActorRuntime instance() {
        UserActorRuntime local = INSTANCE.get();
        if (local != null) {
            return local;
        }
        UserActorRuntime created = new UserActorRuntime();
        // 并发首次访问时可能有两个实例；登记对同一个类幂等，留下哪个都一样。
        return INSTANCE.compareAndExchange(null, created) == null ? created : INSTANCE.get();
    }

    @Override
    public boolean submit(long userId, Runnable task) {
        if (userId <= 0 || task == null) {
            return false;
        }
        try {
            submit(keyOf(userId), task);
            return true;
        } catch (RejectedExecutionException e) {
            // 邮箱满 / runtime 已关闭：交给调用方决定回落或放弃（这里不重试、不直跑）。
            return false;
        }
    }

    private static ActorKey keyOf(long userId) {
        return ActorKey.of(MODULE, TYPE, userId);
    }

    /**
     * 用户 actor 的归属域 = 该用户所属的合服单元。
     * <p>
     * <b>只在创建邮箱时调用一次</b>，所以必须是<b>非阻塞本地查询</b>：
     * {@code unitIdOfUserAnywhere} 读的是内存拓扑快照，不查库、不走 RPC。
     * <p>
     * 拓扑还没就绪（单测 / 极早期启动）时返回 {@code null}（不参与归属域批量关闭）：
     * 生产路径上引擎先于用户 actor 初始化，不会走到这个分支。
     */
    @Override
    protected ActorScope scopeOf(ActorKey actorKey) {
        try {
            OptionalInt unitId = ZoneService.instance.getTopologySnapshot().unitIdOfUserAnywhere(actorKey.id());
            return unitId.isPresent() ? new ActorScope("unit", unitId.getAsInt()) : null;
        } catch (IllegalStateException engineNotReady) {
            return null;
        }
    }
}
