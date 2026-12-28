package com.zyd.game.gameserver;

import com.zyd.game.gameserver.config.ConfigInitialManager;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.user.UserService;
import com.zyd.game.gameserver.zone.ZoneService;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 基础设施的初始化 / 销毁顺序，<b>与引擎无关</b>。
 *
 * <p><b>为什么单独一个类</b>：这段顺序（资源库 → 配置链 → 事件监控 → 区服，
 * 销毁严格逆序 + 先排空）是<b>本工程的知识</b>，不是引擎的知识。观察者
 * （{@code EngineServerObserver}）只做「钩子 → 本类」的映射，顺序只写在这里一处 ——
 * 顺序错了不会编译失败，只会表现为「某一步拿到 null 然后 NPE」，报错点离真正原因很远。
 *
 * <p><b>顺序不能改</b>：{@link ConfigInitialManager} 内部已是有序列表
 * （工作区配置 → 数据库 → Redis → 计数器 → 对象存储 → 调度 → 公共配置缓存 → 异步日志），
 * 后者依赖前者的产物；区服加载放在最后，因为登录链要查区服（{@code ZoneService}）。
 *
 * <p><b>失败语义</b>：{@link #init()} 里任何一步抛异常都向上传播（不降级成「半可用」——
 * 那会变成「服务在跑、但登录全失败」），<b>但在传播之前先把自己已经开的步骤逆序释放</b>。
 *
 * <p><b>为什么要自己回收，不能指望引擎</b>：引擎只回滚「已经进入 initialized 列表的组件」，
 * 而观察者（{@code EngineServerObserver}）是<b>在 init 里抛异常</b>的那一方 ——
 * 它从来没成功返回，因此不会进那个列表，引擎也就不会调它的 destroy。也就是说：
 * 「引擎回滚有效」这句话只对引擎自己的连接池/工作线程成立，对基础设施这 4 段<b>不成立</b>
 * （2026-10-30 复核，见 {@code platform-results/2026-10-30_R00/}）。所以账本和逆序回收必须在这里。
 *
 * <p><b>账本口径</b>：<b>先记账再执行</b>。原因是有一步（{@code ConfigInitialManager}）内部还有 8 小步
 * （原 9 小步；RMI 注册中心已于 2026-11-16 随外部引擎路径删除），
 * 它自己用 {@code index} 记进度，失败时 {@code destory()} 会从 {@code index-1} 逆序收回 ——
 * 如果等它成功返回才记账，那半截就永远没人收。其余三步的 stop 都已核对为幂等/空安全
 * （{@code ResourceRoot.destroy} 空实现、{@code ZoneService.destroy} 先 stop 再 destroy
 * 且对未初始化的管理者判空）。
 *
 * <p><b>并发</b>：调用方（引擎）保证 init/destroy 不并发、且成对调用；本类不加锁，
 * 只持有「已开步骤」的栈，且只有启动/关闭线程访问它。引擎保证同一进程只 start 一次，
 * 所以 {@link #init()} 开头的 {@code clear()} 不会丢下未销毁的步骤。
 */
public class InfrastructureBootstrap {

    /**
     * 排空预算：开始下一个保存的时间上限。
     *
     * <p>取值理由：正常一次在线记录保存是单条 upsert（毫秒级），5 秒足够刷几千个用户；
     * 而关服总预算通常按「分钟」给，留出余量给后面的连接池/RMI 释放。
     * 注意它不是单次保存的硬超时（见 {@code UserDrainOnShutdown} 的说明）。
     */
    static final long DRAIN_TIMEOUT_MS = 5_000L;

    /** 成功完成的 init 次数（进程内）。探针用它判断「桥到底被调过没有」，不靠翻日志。 */
    private static final AtomicInteger COMPLETED_INIT = new AtomicInteger();

    /** 成功完成的 destroy 次数（进程内）。 */
    private static final AtomicInteger COMPLETED_DESTROY = new AtomicInteger();

    /** init 抛过异常的次数（进程内）。>0 说明启动期已经失败并回滚过。 */
    private static final AtomicInteger FAILED_INIT = new AtomicInteger();

    /**
     * 一个初始化步骤：{@code start} 正序执行、{@code stop} 严格逆序回收。
     *
     * <p><b>约定</b>：{@code stop} 必须幂等且能承受「{@code start} 只做了一半」——
     * 因为账本是先记账再执行的（理由见类注释）。这条约定是给实现者的约束，
     * 不是运行时能校验的东西，所以每个默认步骤的 stop 都在 {@link #defaultSteps()} 里点名核对过。
     */
    interface Step {
        String name();

        void start();

        void stop();
    }

    private final List<Step> steps;

    /** 关服时是否先排空在线用户。测试替身关掉它：替身不连库，排空只会打一条无意义的失败日志。 */
    private final boolean drainOnlineUsersOnDestroy;

    /** 已开步骤（栈顶是最后开的那个）。只有启动/关闭线程访问，见类注释的并发约定。 */
    private final Deque<Step> started = new ArrayDeque<Step>();

    private boolean initCompleted;

    public InfrastructureBootstrap() {
        this(defaultSteps(), true);
    }

    InfrastructureBootstrap(List<Step> steps, boolean drainOnlineUsersOnDestroy) {
        this.steps = steps;
        this.drainOnlineUsersOnDestroy = drainOnlineUsersOnDestroy;
    }

    /**
     * 生产顺序：资源库 → 配置链 → 事件监控 → 区服。
     *
     * <p>为什么用 lambda 而不是方法引用直接取单例：方法引用会在<b>构造本对象</b>时触发
     * {@code ZoneManager} / {@code ResourceRoot} 的类初始化，而这两个类的静态块会读配置、建监听器 ——
     * 那会把「类初始化时点」提前到「观察者被反射创建时」，与原来的启动顺序不一致。
     * lambda 只在步骤真正执行时才触达单例，时点与改造前一致。
     */
    static List<Step> defaultSteps() {
        List<Step> list = new ArrayList<Step>(4);
        list.add(new NamedStep("资源库",
                () -> ResourceRoot.init(), () -> ResourceRoot.destroy()));
        list.add(new NamedStep("配置链（DB/Redis/计数器/对象存储/调度/公共配置/异步日志）",
                () -> ConfigInitialManager.INSTANCE.initial(), () -> ConfigInitialManager.INSTANCE.destory()));
        list.add(new NamedStep("区服加载",
                () -> ZoneService.instance.init(), () -> ZoneService.instance.destroy()));
        return list;
    }

    /** 进程内证据：成功完成的 init 次数。 */
    public static int completedInitCount() {
        return COMPLETED_INIT.get();
    }

    /** 进程内证据：成功完成的 destroy 次数。 */
    public static int completedDestroyCount() {
        return COMPLETED_DESTROY.get();
    }

    /** 进程内证据：init 抛异常的累计次数。 */
    public static int failedInitCount() {
        return FAILED_INIT.get();
    }

    /** 按「资源 → 配置链 → 事件监控 → 区服」初始化；失败时先逆序回收已开步骤再抛出。 */
    public void init() {
        started.clear();
        initCompleted = false;
        MainLogger.defaultLog.info("<InfrastructureBootstrap> 基础设施初始化开始");
        try {
            for (Step step : steps) {
                // 先记账再执行：步骤内部可能已经建了一半，失败后必须让它自己逆序收回（见类注释）。
                started.push(step);
                MainLogger.defaultLog.info("<InfrastructureBootstrap> 初始化 {}", step.name());
                step.start();
            }
            initCompleted = true;
            COMPLETED_INIT.incrementAndGet();
            MainLogger.defaultLog.info("<InfrastructureBootstrap> 基础设施初始化完成");
        } catch (Throwable t) {
            FAILED_INIT.incrementAndGet();
            MainLogger.defaultLog.error("<InfrastructureBootstrap> 基础设施初始化失败，开始逆序回收已开步骤", t);
            rollback();
            rethrow(t);
        }
    }

    /** 严格逆序销毁；第一步是关服排空（必须在销毁区服/连接池之前）。 */
    public void destroy() {
        if (started.isEmpty()) {
            // 正常关服不会走到这里（init 成功过，账本里就有步骤）。走到这里说明是「启动失败已自行回滚」
            // 或「引擎在没初始化的情况下调了 destroy」—— 两者都不该再去碰任何全局单例。
            MainLogger.defaultLog.info("<InfrastructureBootstrap> 基础设施销毁跳过：账本为空（未初始化或已回滚）");
            return;
        }
        MainLogger.defaultLog.info("<InfrastructureBootstrap> 基础设施销毁开始");
        if (drainOnlineUsersOnDestroy && initCompleted) {
            // 先排空：把在线用户的在线记录刷一遍。必须在销毁区服/连接池之前，
            // 否则保存会打在已关闭的连接池上（现象是每人一条保存失败）。
            drainOnlineUsersBeforeShutdown();
        }
        rollback();
        COMPLETED_DESTROY.incrementAndGet();
        MainLogger.defaultLog.info("<InfrastructureBootstrap> 基础设施销毁完成");
    }

    /**
     * 逆序回收账本里的全部步骤。
     *
     * <p>每一步单独 try/catch：一个步骤回收失败不能拦住其余步骤（否则第一个失败会让后面的连接池/
     * RMI 永远不释放，表现是「进程退不掉」）。失败必须可见（带步骤名 + 堆栈）。
     */
    private void rollback() {
        while (!started.isEmpty()) {
            Step step = started.pop();
            try {
                MainLogger.defaultLog.info("<InfrastructureBootstrap> 销毁 {}", step.name());
                step.stop();
            } catch (Throwable t) {
                MainLogger.defaultLog.error("<InfrastructureBootstrap> 步骤回收失败（继续回收其余步骤）：{}",
                        step.name(), t);
            }
        }
        initCompleted = false;
    }

    /** 原样抛出 init 的失败；受检异常包一层并保留原因，不吞、不改类型。 */
    private static void rethrow(Throwable t) {
        if (t instanceof RuntimeException) {
            throw (RuntimeException) t;
        }
        if (t instanceof Error) {
            throw (Error) t;
        }
        throw new IllegalStateException("<InfrastructureBootstrap> 基础设施初始化失败（受检异常）", t);
    }

    /** 名字 + 两个动作的最小步骤实现；{@code start}/{@code stop} 的语义由传入的 lambda 决定。 */
    private static final class NamedStep implements Step {
        private final String name;
        private final Runnable start;
        private final Runnable stop;

        private NamedStep(String name, Runnable start, Runnable stop) {
            this.name = name;
            this.start = start;
            this.stop = stop;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public void start() {
            start.run();
        }

        @Override
        public void stop() {
            stop.run();
        }
    }

    /**
     * 关服排空：保存仍在线的用户的在线记录，并把结果打进日志。
     *
     * <p>失败不阻断关服：排空是「尽量少丢数据」，不是「必须成功才能关」。
     * 结果里带 total/flushed/failed/timedOut/notFlushed，异常退出时据此判断丢了哪些人。
     * 注意摘要里的 {@code flushed} 只表示「没抛异常」，不代表落库（见 {@code mainserver/docs/lifecycle-and-concurrency.md} §9）。
     *
     * <p><b>{@code total=0} 是正常形态，不是漏排</b>（2026-11-10 用真实关服日志核实）：
     * 引擎按 {@code LifecycleStage} 逆序回滚，{@code TRANSPORT} 早于 {@code OBSERVER} ——
     * 传输层回滚时 {@code SessionManager} 会逐个关会话并发布 {@code SessionCloseEvent}，
     * 业务侧 {@code doCloseIOSession} 在那时就完成落库并把用户摘出在线表。
     * 证据：{@code platform-results/2026-11-02_T06-A/11-own-engine-business.log} 第 274–290 行
     * （shutdown → 会话关闭 → doCloseIOSession → 扩展销毁 → 观察者销毁 → 排空 total=0）。
     *
     * <p>所以本方法只在<b>会话没走正常关闭路径</b>时命中（例如关闭过程中会话关闭抛错）。
     * 命中本身就是要关注的信号：说明有一条兜底链路被用上了，因此打 WARN 而不是 INFO。
     */
    private void drainOnlineUsersBeforeShutdown() {
        try {
            String summary = UserService.instance.drainOnlineUsersForShutdown(DRAIN_TIMEOUT_MS);
            int total = totalOf(summary);
            boolean clean = summary.contains("failed=0") && summary.contains("timedOut=false");
            if (total == 0) {
                MainLogger.defaultLog.info("<InfrastructureBootstrap> {}（无人在线：会话已在传输层关闭时落库，"
                        + "这是正常形态；排空是兜底，见 lifecycle-and-concurrency.md §7.5）", summary);
            } else if (clean) {
                // 兜底命中：有会话没走正常关闭路径。它不一定是故障，但值得在日志里显眼。
                MainLogger.defaultLog.warn("<InfrastructureBootstrap> 关服排空（兜底命中）{} —— 有 {} 个用户仍在在线表里，"
                        + "说明会话没走正常关闭路径；据此判断是否有会话关闭失败", summary, total);
            } else {
                MainLogger.defaultLog.warn("<InfrastructureBootstrap> {}", summary);
            }
            retryPendingOnlineSaves();
        } catch (Throwable t) {
            // 排空失败不能拦住关闭，但必须可见（否则「关服没报错」会被读成「数据都保存了」）。
            MainLogger.defaultLog.error("<InfrastructureBootstrap> 关服排空失败，后续销毁继续", t);
        }
    }

    /**
     * 关服是「写失败的日在线秒数」的最后一次机会（之后进程结束，重试队列随之消失）。
     *
     * <p><b>为什么与排空分开</b>：排空只管「此刻还在线」的人；已经注销、但当时保存失败进了队列的人
     * 不在排空范围内 —— 两者都要在关服时收一遍。
     *
     * <p>每次失败/丢弃已经由队列自己记过 WARN（带 userId 与原因），这里只回一行总结，
     * 否则关服日志里只有那些 WARN，看不出「最后补上了几个、还剩几个」。
     */
    private void retryPendingOnlineSaves() {
        try {
            int remaining = UserService.instance.retryPendingOnlineSaves();
            if (remaining > 0) {
                MainLogger.defaultLog.warn("<InfrastructureBootstrap> 关服补写日在线秒数：仍有 {} 个用户没写成"
                        + "（明细见前面的 WARN；这一段时长已丢失）", remaining);
            }
        } catch (Throwable t) {
            // 补写失败同样不能拦住关闭。
            MainLogger.defaultLog.error("<InfrastructureBootstrap> 关服补写日在线秒数失败，后续销毁继续", t);
        }
    }

    /** 从 {@code Result#describe()} 的文本里取 {@code total=}；取不到返回 -1（宁可走 WARN 分支）。 */
    static int totalOf(String summary) {
        int at = summary.indexOf("total=");
        if (at < 0) {
            return -1;
        }
        int end = at + "total=".length();
        while (end < summary.length() && Character.isDigit(summary.charAt(end))) {
            end++;
        }
        try {
            return Integer.parseInt(summary.substring(at + "total=".length(), end));
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
