package com.zyd.game.actor.pool;

import com.zyd.game.actor.pool.internal.ActorManager;
import com.zyd.game.actor.pool.internal.TypePermitReporter;

import java.util.ArrayList;
import java.util.List;

/**
 * Actor 运行时的<b>观测出口</b>。我只暴露读数，不提供任何"改运行态"的入口。
 * <p>
 * 唯一一个非读数的方法是 {@link #setPermitExpansionListener}：它<b>不改变</b>调度或额度，
 * 只是把"已经发生的扩容"再往外送一份（GM / 运维联动）。为什么把它放在这里：
 * 它与读数同源、同线程（周期上报），放到别处反而要再造一个门面。
 * <p>
 * 为什么单独一个类而不是把方法加在 {@link ActorManager} 上：{@code ActorManager} 是包内实现
 * （不声明 public，避免业务绕过模块契约直接提交）。监控/运维只需要"看"，不需要"改"，
 * 因此把只读能力单独暴露在 public 门面上 —— 权限边界与代码可见性边界就一致了。
 * <p>
 * 用法示例（定时任务里采样）：
 * <pre>{@code
 * for (ActorRuntimeStats stats : ActorRuntimeMonitor.snapshot()) {
 *     if (stats.rejectedSubmissions() > 0 || stats.passivationFailures() > 0) {
 *         MainLogger.defaultLog.warn("<ActorMonitor> {}", stats.summary());
 *     }
 * }
 * }</pre>
 */
public final class ActorRuntimeMonitor {

    private ActorRuntimeMonitor() {
    }

    /**
     * 采集所有已创建档位的运行态快照。我只遍历已创建的档位：未创建的不该被顺手拉起来。
     * <p>
     * 未被创建过的档位不会出现在结果里；已关闭的档位会带 {@code shutdown=true}
     * （其计数是关闭前的累计值，便于排查"关闭前发生了什么"）。
     */
    public static List<ActorRuntimeStats> snapshot() {
        return new ArrayList<>(ActorManager.INSTANCE.stats());
    }

    /**
     * 采集单个 lane 的快照。「未创建」返回 {@code null} 而不是空对象：调用方能分清「没有」和「有但全 0」。
     */
    public static ActorRuntimeStats snapshot(ActorLane lane) {
        for (ActorRuntimeStats stats : snapshot()) {
            if (stats.lane() == lane) {
                return stats;
            }
        }
        return null;
    }

    /**
     * 采集<b>按模块</b>的并发额度快照。我按已注册模块逐条给，读的人不必自己对着配置拼。
     * <p>
     * 与 {@link #snapshot()} 的分工：那个是"整个档位怎么了"（邮箱数、ready 队列、拒绝总数），
     * 这个是"<b>哪个模块</b>拿到了多少额度、用了多少"。
     * 调窗口/分配额度时先看后者：一个模块长期贴着额度说明它需要更多，
     * 远低于额度说明瓶颈不在额度 —— 只看档位合计是分不出来的。
     * <p>
     * 用法示例（压测收尾或定时任务里采样）：
     * <pre>{@code
     * for (TypePermitStats stats : ActorRuntimeMonitor.modulePermitSnapshot()) {
     *     MainLogger.defaultLog.info("<ActorMonitor> {}", stats.summary());
     * }
     * }</pre>
     *
     * @return 每个已注册模块一条；没有注册任何模块时为空列表
     */
    public static List<TypePermitStats> modulePermitSnapshot() {
        return new ArrayList<>(ActorManager.INSTANCE.typePermitStats());
    }

    /**
     * 取单个类型的 cap 快照。「未注册」返回 {@code null}：写错类型名时能当场看出来。
     */
    public static TypePermitStats modulePermitSnapshot(String actorType) {
        for (TypePermitStats stats : modulePermitSnapshot()) {
            if (stats.actorType().equals(actorType)) {
                return stats;
            }
        }
        return null;
    }

    /**
     * 关闭某个归属域下的全部 actor（公开门面；{@code ActorManager} 本身在 internal 包）。
     * <p>
     * 语义与失败口径见 {@code ActorManager#closeScope}：closing 期间拒绝创建、超时的 actor 不摘除、
     * 返回实际摘除数量。调用方（排空协调器）必须在<b>刷库之后</b>调用。
     */
    public static java.util.concurrent.CompletableFuture<Integer> closeScope(
            ActorScope scope,
            ActorShutdownDisposition disposition,
            long timeoutMs) {
        return ActorManager.INSTANCE.closeScope(scope, disposition, timeoutMs);
    }

    /** 清除 closing 标记，允许该 scope 重新创建 actor（切回本机时调用）。 */
    public static void openScope(ActorScope scope) {
        ActorManager.INSTANCE.openScope(scope);
    }

    /** 各 lane 的归属域索引摘要（scope 数、actor 数、top 5）。只读、无副作用。 */
    public static String scopeSummary() {
        return ActorManager.INSTANCE.scopeSummary();
    }

    /**
     * 注册额度扩容的通知出口（{@code null} = 清除）。GM / 运维联动就接在这里。
     * <p>
     * <b>为什么放在观测门面上</b>：这里的语义是"把已经发生的事实再往外送一份"，
     * 不是"让外部决定要不要扩" —— 扩容的依据（{@code denied > 0}）只有本进程有，
     * 让 GM 反向修改额度会造成两个写者互相覆盖、且改动无法追溯到某次观测。
     * <p>
     * <b>调用线程</b>：回调在 {@code TypePermitReporter} 的周期线程上同步发生（默认 60 秒一次），
     * 所以实现里不要做长耗时阻塞；抛出的异常会被降级成 WARN，不会让上报线程退出。
     *
     * @param listener 监听器；{@code null} 表示只保留日志、不再外送
     */
    public static void setPermitExpansionListener(ActorPermitExpansionListener listener) {
        TypePermitReporter.setExpansionListener(listener);
    }
}
