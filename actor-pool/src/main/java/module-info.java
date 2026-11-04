/**
 * Actor 运行时（线程池版；底层架构包，谁都可以依赖它、它不依赖任何自有模块）。
 *
 * <h2>与 actor-virtual 的关系</h2>
 * 两个模块是<b>同一套设计的两份执行载体</b>：调度结构、策略、回收、观测、有状态 actor 一致，
 * 唯一差异是 mailbox 跑在哪里 —— 这里是一个固定大小的共享平台线程池
 * （{@code ActorControlPlane}），那边是虚拟线程。
 * <p>
 * 因为两边都要有自己的 {@code ActorKey} / {@code ModuleActorEntry} / {@code ManagedActor}，
 * 包名必须不同（JPMS 不允许 split package），所以这里用 {@code com.zyd.game.actor.pool}。
 * <b>两种 actor 实例不可互换</b>：一个进程同时装两套时，各自独立注册、独立关闭。
 *
 * <h2>我为什么只导出一个包</h2>
 * 对外 API 在 {@code com.zyd.game.actor.pool}，实现都在
 * {@code com.zyd.game.actor.pool.internal}。后者<b>刻意不导出</b> ——
 * 那里的类型必须是 {@code public}（跨包使用需要），但模块外读不到，
 * 于是"内部实现"与"对外 API"之间有了<b>机制</b>上的边界，而不只是文档约定。
 *
 * <h2>本模块特有的约束（改代码前必读）</h2>
 * <ul>
 *   <li><b>窗口被池大小封顶</b>：{@code window = min(核数 × 倍数, Common.sharedWorkerPoolSize)}，
 *       被封顶时打 WARN。要更高并发必须同时抬高 {@code sharedWorkerPoolSize}；</li>
 *   <li><b>工作池有界 + CallerRunsPolicy</b>：池与队列都满时由 dispatcher 线程执行 mailbox，
 *       所以 {@code ActorRuntime.runMailbox} 里有"我在 dispatcher 线程上就只跑一个时间片"的保护 ——
 *       去掉它会让单个热点 actor 饿死 ready 队列里的其它 actor；</li>
 *   <li><b>控制面定时池 2 个线程</b>：watchdog + 周期扫描 + 事件触发的立即扫描共用它。
 *       减到 1 会让立即扫描排队，表现为"事件通道配了却没提前扫"。</li>
 * </ul>
 *
 * @see com.zyd.game.actor.pool
 */
module com.zyd.game.actor.pool {

    /** 日志（{@code ActorLog} 用 SLF4J 门面；日志器名 {@code com.zyd.game.actor.pool.default}）。 */
    requires transitive org.slf4j;

        /** {@code actor_runtime.xml} 的解析。我用 JDK 自带 DOM，不引第三方解析器 —— 底层包多一个依赖就多一份传递负担。 */
    requires java.xml;

        /** 唯一的对外包。我只导出它，{@code internal} 刻意不导出。 */
    exports com.zyd.game.actor.pool;
}