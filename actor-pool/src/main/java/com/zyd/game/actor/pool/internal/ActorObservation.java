package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.TypePermitStats;

/**
 * Actor 框架<b>观测面</b>的总开关与清单：集中回答"加在哪、代价多少、怎么一次关掉"。
 * <h2>为什么需要这个类</h2>
 * 为了给 {@code actor_runtime.xml} 的 {@code <Type ... cap="..."/>} 定值，框架里加了几处观测代码。
 * 它们落在<b>生产类</b>里（{@code ActorRuntime} / {@code ActorRuntimeObservability} /
 * {@code ActorMailbox} / {@code ActorManager}），
 * 所以必须有一个地方集中回答三个问题：<b>加在哪、代价多少、怎么一次关掉</b>。
 * 散在各处注释里等于没有 —— 上线前要评估的人找不到全集，出问题时也关不干净。
 * <p>
 * <b>注意区分两类</b>：下面这张表是"<b>为定模块额度临时加的观测</b>"（受总开关控制）；
 * 而运行态画像那四个计数器（背压 / 调度失败 / passivation 失败 / 快照本身）是
 * {@link ActorRuntimeObservability} 的常驻职责，<b>不受</b>总开关控制 ——
 * 关掉它们就没法回答"背压发生了吗、执行器可用吗"。清单见该类的类注释。
 * <h2>观测面清单（这是唯一一份，新增观测点必须登记到这里）</h2>
 * <table border="1">
 *   <caption>每一处的路径与代价</caption>
 *   <tr><th>位置</th><th>触发频率</th><th>代价</th><th>受总开关控制</th></tr>
 *   <tr>
 *     <td>{@link TypePermitGate#tryAcquire()} 的峰值更新</td>
 *     <td><b>热路径</b>：每次"拿到类型 cap 许可"一次（粒度是邮箱时间片，不是单条消息）</td>
 *     <td>一次 {@code AtomicInteger.accumulateAndGet}（无分配、无锁）</td>
 *     <td>是</td>
 *   </tr>
 *   <tr>
 *     <td>{@code ActorRuntimeObservability#recordTypePermitDenied}</td>
 *     <td>慢路径：只在<b>拿不到</b>类型 cap 许可时（该分支本来就要 park 1ms）</td>
 *     <td>一次 map 查找 + 一次 {@code LongAdder} 自增（外加一次 actorId 解析）</td>
 *     <td>是（关闭时连这个计数都不维护：观测面要么全开、要么全关，
 *         不留"关掉了但还有一半在跑"这种需要逐处确认的状态）</td>
 *   </tr>
 *   <tr>
 *     <td>{@code TypePermitReporter} 的周期上报</td>
 *     <td>默认每 60 秒一次，单线程 daemon</td>
 *     <td>一次快照分配（每类型一个 {@code TypePermitStats} 记录 + 一行字符串）</td>
 *     <td>是</td>
 *   </tr>
 *   <tr>
 *     <td>{@code ActorRuntimeStats} 的回收面三个数
 *         （{@code recyclableMailboxes} / {@code scannedMailboxes} / {@code recycledMailboxes}
 *         与三条通道的触发计数）</td>
 *     <td>只在 {@code stats()} 被调用时读取（监控任务定时采样，不在任何热路径上）</td>
 *     <td>三个 {@code volatile} 读（其中两个 {@code LongAdder.sum()}）；<b>不在提交路径上</b>，
 *         不产生运行期开销</td>
 *     <td>否 —— 它们不是"为了调参临时加的观测"，而是<b>回收是否生效的判据</b>：
 *         关掉它就没法回答"扫描在跑吗、回收发生吗"。三个数各自的累加点也都在冷路径
 *         （邮箱创建 / 摘除 / 每轮扫描一次）</td>
 *   </tr>
 *   <tr>
 *     <td>{@code ActorRuntimeMailboxRecycler} 的空转保护（"要求回收的邮箱数"）
 *         <b>属于提交热路径</b></td>
 *     <td><b>热路径</b>：每次提交一次读（ 之后）</td>
 *     <td>一次 {@code AtomicInteger.get()}（volatile 读、零分配）。<b>净减</b>：
 *         它短路掉的正是原来的"取当前时间 + 两次百分比除法 + 两次比较"</td>
 *     <td>否 —— 它是<b>短路判据而不是观测</b>：关掉它等于关掉回收（可回收的 actor 永远扫不到）</td>
 *   </tr>
 *   <tr>
 *     <td>{@code ActorMailbox#sliceStartedAtMillis}（时间片开始时间的写 / 读）与
 *         {@code ActorRuntimeObservability#onSliceFinished}</td>
 *     <td><b>热路径</b>：每个邮箱时间片开始写一次、结束读一次并取一次结束时刻</td>
 *     <td>一次 {@code System.currentTimeMillis()}（vDSO）+ 一次 volatile 写 +
 *         一次 volatile 读与阈值比较；无分配、无锁</td>
 *     <td>否 —— 它是"运行态画像"：看门狗靠它定位卡住的消息体，不必每秒全量遍历所有邮箱；
 *         片尾补判让慢片告警不依赖看门狗 tick 落点。关掉它就等于关掉慢片检测</td>
 *   </tr>
 *   <tr>
 *     <td>{@code ActorTypeEntry} 构造时的一行启动日志</td>
 *     <td>启动期每类型一次</td>
 *     <td>一行日志</td>
 *     <td>否（启动期，可忽略）</td>
 *   </tr>
 * </table>
 * <p>
 * <b>结论（实测，不是估计）</b>：落在热路径上的有两处 ——
 * 峰值更新（一次原子操作），以及时间片时间戳与慢片补判（一次时钟读取 + 两次 volatile 访问，
 * 与同一 {@code finally} 里的 {@code runningSlices.remove} 同量级）。
 * 峰值更新的单线程实测 {@code AtomicInteger.accumulateAndGet} = <b>8.10 ns/op</b>
 * （{@code target/AtomicOpCost.java}，1 亿次取平均）——
 * 而同一模块的许可只由<b>该档位的单个 dispatcher 线程</b>获取，
 * 所以这个计数器在生产里是<b>无竞争</b>的，8.10 ns 就是真实值（不是竞争下的悲观值）。
 * 换算：100 万次/秒 = 8.10 ms/s = 单核的 <b>0.81%</b>；1000 万次/秒才到单核的 8.1%。
 * 而类型 cap 许可的获取粒度是<b>邮箱时间片</b>（不是单条消息），
 * 所以"每秒百万次"只有时间片极短时才可能出现。
 * <p>
 * 端到端也量过：内置模拟负载（{@code --io=0}，约 180 万 msg/s）开关各 8 次，
 * 中位数差 −4.67%；改成<b>交替运行</b>消除机器漂移后（6 对，约 180 万 msg/s），
 * 逐对差异 −11.21% ~ +8.30%、中位数 −2.36% —— <b>符号会翻转，落在噪声里</b>。
 * 所以结论是"测不出代价"，而不是"测出没有代价"；上面那个 8.10 ns/op 才是可外推的依据。
 * <p>
 * 其余两处（{@link TypePermitStats}、{@code TypePermitReporter}）都不在任何热路径上：
 * 前者是上报时才分配的数据载体，后者是 60 秒一次的 daemon 线程任务。完整清单见本类上方的表。
 * <p>
 * 但"实测过"不等于"该一直开着"：这套观测是"为了定类型 cap 临时要的数据"，
 * 不是服务运行的必要条件，所以<b>生产默认关闭</b>（见下节）。
 *
 * <p>
 * <b>重审条件</b>：上面"测不出代价"的结论以当前时间片粒度和并发窗口为前提。
 * 当时间片显著变短（每片消息数降到个位数）、并发窗口大幅扩大且慢片告警开始频繁触发，
 * 或新一轮 JFR 显示 {@code onSliceFinished} / {@code warnIfSlow} / {@code currentTimeMillis}
 * 稳定进入热点且交替压测出现同向差异时，重新评估这一行的存废与实现。
 * 替代方案的成本已量过一次：{@link ActorRuntime} 的 {@code runningSlices} 试过改为现算并回滚
 * （{@code ActorThroughputBench} 吞吐 −3.7% / −5.4%，且 {@code stats()} 从 O(1) 退化为 O(邮箱数)），
 * 不要不测就重做同一件事。
 *
 * <h2>怎么开 / 怎么关</h2>
 * <pre>{@code
 * -Dcom.zyd.game.actor.pool.observe=true     开启（要收集数据时显式打开）
 * （不设置或设成别的值）          关闭 —— 生产默认
 * }</pre>
 * 关闭时：峰值不再统计，<b>周期上报也一起停</b>。
 * <p>
 * <b>为什么生产默认关闭</b>：这套观测是"为了定类型 cap 而临时要的数据"，
 * 不是服务运行的必要条件。默认关闭意味着<b>线上零观测开销、零额外日志</b>，
 * 代价只是"要数据时必须显式打开并重启"。反过来（默认开启）会让每一台生产机
 * 都在为一个大多数时候没人看的目标付出代价，而且"怎么关"要靠人去查文档。
 * <p>
 * <b>为什么上报必须跟着一起停</b>，而不是继续打印 {@code peak=0}：{@code peak=0} 有两种含义 ——
 * "这个类型这一轮真没流量"与"观测被关了"，而读的人只会按前者理解，
 * 得出"这个模块不需要额度"的反结论。观测面宁可什么都不输出，也不能输出会被误读的数字。
 * <p>
 * 另外 {@code TypePermitReporter} 自己还有一个周期开关
 * （{@code TypePermitReporter#INTERVAL_PROPERTY}，即 {@code com.zyd.game.actor.pool.modulePermitReportMillis}），它只在<b>总开关已开</b>时才起作用：
 * 总开关决定"这套观测跑不跑"，周期开关决定"跑起来多久打一行"。
 *
 * <h2>取值时机</h2>
 * {@link #ENABLED} 是 {@code static final}，在类初始化时读一次系统属性。
 * 之后 JIT 把它当常量，因此 {@code if (ActorObservation.ENABLED)} 这类判断
 * <b>不产生运行时代价</b>（关闭时对应分支会被消除）。
 * 代价是<b>运行中改属性不生效，必须重启</b> —— 这是有意的：
 * "运行中能改"会让"这次数字是开着还是关着测的"变成不可复现的问题。
 */
public final class ActorObservation {

    /**
     * 总开关的系统属性名。我要求只有显式设成 {@code true}（忽略大小写与首尾空白）才开启，白名单比黑名单更不容易误判。
     * <p>
     * <b>名字是冻结的运行时契约</b>：启动脚本、压测工具（{@code RunOwnEngineBaseline} 在 main 第一行
     * {@code System.setProperty}）都按它写，改值等于让"我开了观测"静默失效。
     * <p>
     * <b>2026-10-27</b>：原来的旧前缀兜底名已删除（不再做静默兼容）。理由：兜底名是上游产品的名字，
     * 而"什么时候能删"永远等不到答案；保留它反而是把一个不属于本模块的名字长期留在对外契约里。
     * 判据：全仓已无任何调用方使用旧名（改动当轮用全量用例验证）。
     */
    static final String ENABLED_PROPERTY = "com.zyd.game.actor.pool.observe";

    /**
     * 观测面是否启用。我只在类初始化时读一次：运行中能改会让"这次数字是开着还是关着测的"变成不可复现的问题。
     * <p>
     * 默认<b>关闭</b>（生产语义）：只有显式写 {@code -Dcom.zyd.game.actor.pool.observe=true} 才开启。
     */
    static final boolean ENABLED = resolveEnabled(System::getProperty);

    /**
     * 解析开关（<b>纯函数</b>，属性读取器由调用方给，便于单测）。
     *
     * @param propertyReader 属性读取器（生产传 {@code System::getProperty}）
     * @return 是否开启
     */
    static boolean resolveEnabled(java.util.function.Function<String, String> propertyReader) {
        return resolveEnabled(propertyReader.apply(ENABLED_PROPERTY));
    }

    /**
     * 解析总开关的取值。我把它做成<b>纯函数</b>，好让用例直接断言"未设置时是关的"。
     * <p>
     * 只有 {@code true}（忽略大小写、允许首尾空白）算开启，其它一律关闭 ——
     * 包括 {@code null}（未设置）、空串、{@code "1"}、{@code "yes"}。
     * <p>
     * 为什么不用"只要不是 false 就算开"那种宽松写法：那样 {@code -D...observe=0}
     * 会被当成开启，而写 {@code 0} 的人显然是想关掉它（与
     * {@code com.zyd.game.actor.pool.modulePermitReportMillis=0} 表示关闭的习惯一致）。白名单比黑名单更不容易误判。
     *
     * @param rawPropertyValue 系统属性的原始值，可为 null
     * @return 是否开启
     */
    static boolean resolveEnabled(String rawPropertyValue) {
        return rawPropertyValue != null && "true".equalsIgnoreCase(rawPropertyValue.trim());
    }

    private ActorObservation() {
    }
}