package com.zyd.game.actor.pool;

import com.zyd.game.actor.pool.internal.ActorManager;

import com.zyd.game.actor.pool.internal.ActorRuntimeDefaults;
import com.zyd.game.actor.pool.internal.ModulePermitReporter;

import java.util.List;

/**
 * Actor 运行时的<b>控制出口</b>。我把"改"单独放一个门面，与只读的 {@link ActorRuntimeMonitor} 分开。
 * <p>
 * 为什么需要它：{@link ActorManager} 是包内可见类型（不让业务绕过模块契约直接提交），
 * 于是"关服时关闭 runtime"这条路径在包外没有任何入口 —— 关服 passivation 与
 * "必须消费"消息的排空都会被跳过，状态静默丢失。把"改"的能力单独放在一个 public 门面上，
 * 权限边界与代码可见性边界就一致了：只读看 {@link ActorRuntimeMonitor}，收尾看本类。
 * <p>
 * <b>本类是本仓库相对上游 上游基础框架工程 版本新增的</b>（其余文件是上游副本 + 包名/日志改写）。
 * 重新同步上游时不要丢掉它。
 * <p>
 * 定位：<b>进程退出路径专用</b>。调用后所有已创建的 runtime 进入不可逆的关闭态：
 * 停止接收 → 丢弃可丢消息 → 关服 passivation → 排空必须消费的消息 → 强制收敛。
 * 之后对该进程内 actor 的任何提交都会失败。
 * <p>
 * 并发约定：{@code ActorManager.shutdown()} 逐个关闭各档位 runtime，各 runtime 用 CAS
 * （{@code shutdownStarted}）保证关闭只执行一次，因此本方法<b>可重复调用</b>，幂等。
 * <p>
 * 使用者必须知道的代价：关闭会等待"必须消费"的消息排空，单个档位最多等 15 秒
 * （{@code ActorRuntimeDefaults.GRACEFUL_SHUTDOWN_TIMEOUT_MS}）；超时后强制收敛，
 * 仍在执行的消息会被中断，未持久化的状态可能丢失。因此<b>必须在关闭下游资源
 * （数据库 / 缓存 / RMI）之前调用</b>，否则消息体里访问下游会立刻失败。
 */
public final class ActorRuntimeControl {

    private ActorRuntimeControl() {
    }

    /**
     * 优雅关闭所有已创建的 runtime。我让它阻塞到排空或超时，调用方才知道"关完了没有"。
     * <p>
     * 幂等：重复调用不会重复执行关闭流程。
     */
    public static void shutdownGracefully() {
        ActorManager.INSTANCE.shutdown();
    }

    /**
     * 启动期配置自检：找出"配置里写了 {@code <Module>} 但没有任何模块登记"的名字，各打一条 WARN。
     * <p>
     * <b>为什么必须由调用方在"启动完成"时调一次</b>：框架里另有一条周期上报也在查同一件事，
     * 但它被 {@code ActorObservation.ENABLED} 门控、<b>默认关闭</b>。于是默认部署下
     * {@code <Module name="ms_sesion">} 这种笔误<b>一个字都不会提示</b>：覆盖不生效、
     * 额度仍用 {@code Common.moduleMaxConcurrentTasks}，而启动日志的
     * {@code source=default(Common)} 与"故意没配"逐字一样。
     * <p>
     * <b>为什么需要外部传"启动完成"这个时点</b>：模块是<b>陆续登记</b>的
     * （每个 {@link ModuleActorEntry} 构造时登记一个）。在第一个模块登记时就查，
     * 会把还没登记的模块全报成"配了没生效" —— 那是误报，比不报更糟。
     * 所以本方法<b>不自己找时机</b>，由知道"所有模块都登记完了"的一方
     * （{@code GameServerEngine.start()} 在命令链跑完之后）调用。
     * <p>
     * 幂等：同一个名字只告警一次，重复调用不会刷屏。
     * <p>
     * 并发约定：只读配置与已登记模块集合，写一个 {@code ConcurrentHashMap.newKeySet()} 去重表；
     * 可在任意线程调用，不阻塞消息路径。
     *
     * @return 本次<b>新</b>告警的名字（已告警过的不再返回）；配置为空或全部匹配时返回空表
     */
    public static List<String> auditConfiguredModules() {
        return ModulePermitReporter.auditConfiguredModulesOnce();
    }
}