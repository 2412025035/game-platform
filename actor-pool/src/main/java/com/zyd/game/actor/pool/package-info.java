/**
 * 自研 Actor 框架（邮箱式，进程内）。
 * <p>
 * <b>对外 API（业务只用这三样）</b>：
 * <ul>
 *   <li>{@link com.zyd.game.actor.pool.ActorTypeEntry} —— 模块入口模板。
 *       一个 module 一个入口类，负责声明档位/并发额度、邮箱参数，并暴露静态方法给业务调用；</li>
 *   <li>{@link com.zyd.game.actor.pool.StatefulActorTypeEntry} —— 有状态入口；
 *       actor 实例由框架托管，业务改内部属性无需加锁；</li>
 *   <li>{@link com.zyd.game.actor.pool.ManagedActor} —— 有状态 actor 基类
 *       （{@code onCreate} / {@code onPassivate} / {@code onDestroy}）。</li>
 * </ul>
 * <b>对外 API（只读观测）</b>：
 * <ul>
 *   <li>{@link com.zyd.game.actor.pool.ActorRuntimeMonitor#snapshot()} —— 采集各档位的运行态快照
 *       （邮箱数、队列深度、背压/调度/passivation 计数），供监控任务定时采样；</li>
 *   <li>{@link com.zyd.game.actor.pool.ActorRuntimeStats} —— 快照数据本身（纯 record，不持有内部引用）。</li>
 * </ul>
 * 配置见 {@link com.zyd.game.actor.pool.ActorRuntimeConfig}（classpath
 * {@code actor-pool/actor_runtime.xml}），键位与流程规则见 {@code actor-virtual} 的
 * {@code actor-key-rules.md}，本包差异见同目录 {@code actor-key-rules.md}。
 * <p>
 * <b>与虚拟线程版（{@code com.zyd.game.actor}）的关系</b>：
 * 本包是它的<b>线程池版</b> —— 调度结构、策略、回收、观测、有状态 actor 全部一致，
 * 唯一差异是 mailbox 的执行载体：那边是虚拟线程（阻塞时让出 carrier），
 * 这里是共享的固定大小平台线程池（见 {@link com.zyd.game.actor.pool.internal.ActorControlPlane}）。
 * 由此带来三条本包特有的规则，改代码前必须先读：
 * <ul>
 *   <li><b>窗口被池大小封顶</b>：{@code window = min(核数 × 倍数, Common.sharedWorkerPoolSize)}，
 *       被封顶时打 WARN。要更高并发必须同时抬高 {@code sharedWorkerPoolSize}；</li>
 *   <li><b>工作池有界 + CallerRunsPolicy</b>：池与队列都满时由 dispatcher 线程执行 mailbox，
 *       所以 {@code ActorRuntime.runMailbox} 里有"我在 dispatcher 线程上就只跑一个时间片"的保护 ——
 *       去掉它会让单个热点 actor 饿死 ready 队列里的其它 actor；</li>
 *   <li><b>控制面定时池 2 个线程</b>：watchdog + 周期扫描 + 事件触发的立即扫描共用它。
 *       减到 1 会让立即扫描排队，表现为"事件通道配了却没提前扫"。</li>
 * </ul>
 * 有状态 actor 的历史设计说明与全部实测数字见
 * {@code archive/module-docs/actor-virtual/actor-stateful-design.md} —— 那份文档记的是<b>虚拟线程版</b>的测量，
 * 本包引用其中的<b>规则</b>，不引用其中的数字（数字与池大小强相关）。
 * <p>
 * <b>内部实现（不是 API，改动不保证兼容）</b>：按"谁拥有什么"分四组，读代码时先定位到组再看类。
 * <p>
 * <b>1) 入口与路由</b>
 * <ul>
 *   <li>{@link com.zyd.game.actor.pool.internal.ActorManager} —— 进程级门面：按 module 路由到 runtime、
 *       按需创建 runtime、把提交转发给 runtime（不含额度与登记逻辑）；</li>
 *   <li>{@code TypeRegistry} —— <b>模块登记表 + 额度表</b>：
 *       一个 module 一个入口类、模块并发许可与 {@code Σ(额度) <= 窗口} 的预算校验、
 *       注销后的遗留邮箱守卫（它持有那把登记锁，{@code ActorManager} 只做转发）；</li>
 *   <li>{@link com.zyd.game.actor.pool.ActorTypeEntry} 的构造路径 ——
 *       登记模块 → 解析额度 → <b>预算校验</b>（同一档位 {@code Σ(额度) <= 窗口}）。</li>
 * </ul>
 * <b>2) 调度与并发（{@link com.zyd.game.actor.pool.internal.ActorRuntime} 及其三个协作者）</b>
 * <ul>
 *   <li>{@link com.zyd.game.actor.pool.internal.ActorRuntime} —— ready 队列、并发窗口、dispatcher 循环、
 *       watchdog、关闭编排。它是"编排者"：具体职责多数已下沉到下面三个协作者；</li>
 *   <li>{@link ActorMailboxInventory} —— <b>邮箱清单</b>：
 *       按 actorId / 模块前缀查询与摘除（模块卸载、关闭收敛、遗留邮箱校验）；</li>
 *   <li>{@link ActorRuntimeMailboxRecycler} —— <b>邮箱回收器</b>：
 *       触发策略（周期 / actor 数 / 资源压力）+ 分段扫描 + 判定摘除，拥有自己的全部状态；
 *       并且<b>空转时一次都不扫</b>（没有任何邮箱要求回收时，提交热路径与扫描节拍都只花一次 volatile 读）；</li>
 *   <li>{@link ActorRuntimeObservability} —— <b>观测面</b>：
 *       四个计数器（背压 / 调度失败 / passivation 失败 / 模块额度被挡）+ 快照组装
 *       （{@link ActorRuntimeStats}）+ 慢时间片告警。它只碰计数器，与调度/窗口/关闭<b>零共享状态</b>
 *       （读 runtime 的 7 个只读读数，见 {@link ActorRuntimeObservabilityPort}）。</li>
 * </ul>
 * <b>3) 单个 actor（{@link com.zyd.game.actor.pool.internal.ActorMailbox}）</b>
 * <ul>
 *   <li>串行执行、有界队列与背压、overflow 补偿、passivation 状态、活动时间戳。
 *       <b>它的状态被 5 条路径共享</b>（提交 / 执行 / 回收 / 关闭 / 调度收尾），
 *       所以它刻意<b>不</b>按职责拆类 —— 理由与标记生命周期表见 {@code archive/module-docs/actor-virtual/actor-stateful-design.md}；</li>
 *   <li>{@link com.zyd.game.actor.pool.internal.PendingItem} 及其实现 —— 队列元素多态
 *       （无状态任务/消息、有状态操作/查询、框架 passivation）。</li>
 * </ul>
 * <b>4) 配置、策略与观测</b>
 * <ul>
 *   <li>{@link com.zyd.game.actor.pool.ActorRuntimeConfig}（+ {@code actor_runtime.xml}）——
 *       档位、窗口、模块额度覆盖；加载期严格校验，非法即失败。
 *       它是<b>不可变模型</b>：解析（默认值回退、XXE 加固、两个池配置键）在
 *       {@code ActorRuntimeConfigParser} 里；</li>
 *   <li>{@link com.zyd.game.actor.pool.internal.ActorRecycleTriggerPolicy} /
 *       {@link com.zyd.game.actor.pool.ActorLifecyclePolicy} —— 两层回收策略
 *       （runtime 级"何时扫描" + actor 级"能否回收"；后者是接口，三种实现：
 *       {@link com.zyd.game.actor.pool.ActorLifecyclePreset}（枚举档位：
 *       ALWAYS_ALIVE / IDLE_*，判定写在枚举里）、
 *       {@link com.zyd.game.actor.pool.ActorIdleTimeoutPolicy}（业务自定义时长）与
 *       {@link com.zyd.game.actor.pool.ActorSubjectOfflinePolicy}（主体离线判据，
 *       由业务在 {@code ActorTypeEntry#isSubjectRecyclable(long)} 里实现））；</li>
 *   <li>{@link com.zyd.game.actor.pool.internal.ActorObservation} / {@code TypePermitGate} /
 *       {@code TypePermitReporter} / {@link com.zyd.game.actor.pool.TypePermitStats} ——
 *       观测面（总开关 + 模块额度峰值/拒绝计数 + 周期上报）；</li>
 *   <li>{@link ActorRuntimeObservability} —— 档位运行态画像（背压 / 调度失败 / passivation 失败 /
 *       模块额度被挡 + 快照 + 慢时间片告警）；<b>与上面那组的分工</b>：上面是"为定模块额度临时加的、
 *       受总开关控制"的观测，这里是"回答'这个档位怎么了'的常驻读数"（不受总开关控制）；</li>
 *   <li>{@link com.zyd.game.actor.pool.internal.ActorRuntimeSettings} /
 *       {@link com.zyd.game.actor.pool.internal.ActorRuntimeDefaults} /
 *       {@link com.zyd.game.actor.pool.internal.ActorControlPlane} —— 参数集、常量、共享控制面资源。</li>
 * </ul>
 * <p>
 * <b>常见改动 → 从哪里下手</b>（这张表是为了省掉"在 40 多个文件里找入口"）：
 * <table border="1">
 *   <caption>任务到入口的对照</caption>
 *   <tr><th>我要改…</th><th>看这些地方</th></tr>
 *   <tr><td>消息怎么被派发 / 排序（关键消息插队、溢出回填）</td>
 *       <td>{@code ActorRuntime.dispatchLoop} / {@code scheduleMailbox} / {@code refillReadyQueueFromOverflow}</td></tr>
 *   <tr><td>一个 actor 能占多少并发</td>
 *       <td>{@code ActorTypeEntry}（额度声明）→ {@code ActorManager.typePermit}（预算校验）
 *           → {@code ActorRuntime.permits}（窗口）</td></tr>
 *   <tr><td>邮箱何时可回收（判定）</td>
 *       <td>{@code ActorLifecyclePolicy.canRecycle}（判定在策略里）→
 *           {@code ActorMailbox.canRecycle}（只做"忙不忙"的过滤 + 委派）</td></tr>
 *   <tr><td>回收何时发起（触发与扫描）</td>
 *       <td>{@link ActorRuntimeMailboxRecycler}（含"没有任何邮箱要求回收时一次都不扫"的空转保护，
 *           以及"数量/压力通道命中后立刻扫"）</td></tr>
 *   <tr><td>某个 actor 该不该回收（按 actor 定制）</td>
 *       <td>入口类覆写 {@code ActorTypeEntry#mailboxLifecyclePolicyOf(ActorKey)}；
 *           维度（用户 / 服）由该覆写自己按 {@code type()} / {@code id()} 判断 ——
 *           框架不提供"维度"概念（2026-09-24 起，见归档设计文档 {@code archive/module-docs/actor-virtual/actor-stateful-design.md} §25.7 的待定事项）</td></tr>
 *   <tr><td>回收到底有没有生效（线上判据）</td>
 *       <td>{@code ActorRuntimeMonitor.snapshot().recycle()} 的三个数 ——
 *           读法与三种组合的含义见 {@code ActorRecycleStats}</td></tr>
 *   <tr><td>关服顺序（停收 → 丢可丢 → passivation → 排空 → 收敛）</td>
 *       <td>{@code ActorRuntime.shutdownGracefully} / {@code forceShutdown}</td></tr>
 *   <tr><td>模块卸载 / 遗留邮箱校验</td>
 *       <td>{@link ActorMailboxInventory} +
 *           {@code ActorManager.unregisterType} / {@code discardTypeMailboxes}</td></tr>
 *   <tr><td>提交路径与背压</td>
 *       <td>{@code ActorMailbox.offer} / {@code submit} / {@code fullReason}</td></tr>
 *   <tr><td>passivation（落库与重试）</td>
 *       <td>{@code ActorMailbox} 的 5 个标记 + {@code finalizePassivation} / {@code onPassivationRetryLater}；
 *           标记生命周期见 {@code archive/module-docs/actor-virtual/actor-stateful-design.md}</td></tr>
 *   <tr><td>观测上报与开关</td>
 *       <td>{@link com.zyd.game.actor.pool.internal.ActorObservation}（总开关）+ {@code TypePermitReporter}
 *           （周期上报）+ {@link com.zyd.game.actor.pool.ActorRuntimeMonitor}（快照）</td></tr>
 *   <tr><td>加/改一个运行态计数，或改快照 {@link ActorRuntimeStats} 的字段</td>
 *       <td>{@link ActorRuntimeObservability}（计数器与组装都在这里）+
 *           {@link ActorRuntimeObservabilityPort}（若需要 runtime 再提供一个只读读数；
 *           <b>成员数就是这次拆分的耦合账单，超过 ~8 个要重新想</b>）</td></tr>
 * </table>
 * <p>
 * <b>文件目录（62 个 .java：导出包 34 个文件含 31 个 public 顶层类型 + {@code internal} 28 个不导出类型，按功能分组 —— 找文件用这张表）</b>
 * <p>
 * 与上面"按谁拥有什么分四组"的分工：上面讲<b>职责与所有权</b>，这里只负责<b>找文件</b>。
 * <b>为什么不拆成子包</b>（2026-09-28 用实测数字重新评估过）：
 * 子目录在 Java 里<b>就是子包</b> —— {@code package a.b.c} 的源文件必须落在 {@code a/b/c/} 下，
 * 而<b>子包不是同一个包</b>：{@code package-private} 的作用域是"同一个包"，
 * 所以把文件挪进子目录后，它原本能访问的包内可见成员立刻访问不到（编译器报"不可访问"）。
 * 也就是说子目录不是"目录组织"，而是<b>移动可见性边界</b>。实测代价：
 * 23 个包内可见类型<b>全部</b>被其它文件引用，拆包就得把它们变成 {@code public}
 * （= 内部实现泄漏成对外 API）；
 * 且核心与其余每一组都是<b>双向</b>依赖（{@code CORE→API} 153 行 / {@code API→CORE} 8 行、
 * {@code CORE→COLLAB} 10 / {@code COLLAB→CORE} 46、{@code CORE→CONF} 26 / {@code CONF→CORE} 2、
 * {@code CORE→OBS} 19 / {@code OBS→CORE} 6、{@code CORE→PEND} 14 / {@code PEND→CORE} 7），
 * 拆包必然形成包级循环，而本工程没有 JPMS（{@code module-info.java} = 0）可用。
 * 判据、数字与"唯一单向的组（策略组）为什么也不该搬"见 {@code actor-virtual} 模块的
 * {@code copilot-instructions.md} §四（包结构）。
 * <ul>
 *   <li><b>业务 API（18 个）</b> —— 业务只用这组：提交形态 + 入口模板 + 有状态基类 + key/档位 +
 *       两个可选能力（满则重试、额度自动扩容）。
 *       {@link ActorAction} / {@link ActorMessage} / {@link ActorQuery} / {@link ActorTask} /
 *       {@link ActorShutdownDisposition} / {@link ActorSubmitRetry} / {@link ActorFactory} /
 *       {@link ActorPermitExpansionPolicy} / {@link ActorPermitExpansion} /
 *       {@link ActorPermitExpansionListener} /
 *       {@link ActorMailboxConfig} / {@link ActorMailboxConfigResolver} /
 *       {@link ActorTypeEntry} / {@link StatefulActorTypeEntry} /
 *       {@link ManagedActor} / {@link PassivationOutcome} /
 *       {@link ActorKey} / {@link ActorLane} / {@link LanePolicy}</li>
 *   <li><b>生命周期与触发策略（7 个）</b> —— "某个 actor 该不该回收" + "何时发起扫描"；
 *       前四个是策略（含业务可用的实现），后三个是内部策略运行态。
 *       {@link ActorLifecyclePolicy} / {@link ActorLifecyclePreset} / {@link ActorIdleTimeoutPolicy} /
 *       {@link ActorSubjectOfflinePolicy} /
 *       {@link ActorRecycleTriggerPolicy} / {@link ActorRecycleTriggerPreset} /
 *       {@link ActorRecycleTriggerState}</li>
 *   <li><b>运行时核心（4 个）</b> —— 编排者：窗口、两条队列、dispatcher 循环、关闭；
 *       外加单 actor 的状态机与进程级门面。
 *       {@link ActorRuntime} / {@link ActorMailbox} / {@link ActorManager} / {@link ActorControlPlane}</li>
 *   <li><b>runtime 的三个协作者（6 个）</b> —— 每个都是"只碰一张共享结构"才拆出来的
 *       （判据见 {@code actor-virtual} 模块的 {@code copilot-instructions.md} §四），
 *       {@code *Port} 是它向 runtime 索取的读数。
 *       {@link ActorMailboxInventory} / {@link ActorMailboxInventoryPort} /
 *       {@link ActorRuntimeMailboxRecycler} / {@link ActorRuntimeMailboxRecyclerPort} /
 *       {@link ActorRuntimeObservability} / {@link ActorRuntimeObservabilityPort}</li>
 *   <li><b>配置与装配（5 个）</b> —— XML 解析与校验 → 不可变参数集 → 默认值/常量 → 装配 runtime。
 *       {@link ActorRuntimeConfig}（模型）/ {@code ActorRuntimeConfigParser}（解析，2026-11-04 拆出）/
 *       {@link ActorRuntimeSettings} / {@link ActorRuntimeDefaults} / {@link ActorRuntimeFactory}</li>
 *   <li><b>观测出口与计数（7 个）</b> —— 对外只读门面 + 快照数据 + 模块额度观测（含总开关与周期上报）。
 *       {@link ActorRuntimeMonitor} / {@link ActorRuntimeStats} / {@link ActorRecycleStats} /
 *       {@link TypePermitStats} /
 *       {@link ActorObservation} / {@link TypePermitGate} / {@link TypePermitReporter}</li>
 *   <li><b>邮箱队列元素（5 个）</b> —— {@link PendingItem} 的多态实现：无状态任务/消息、
 *       有状态操作/查询；框架 passivation 是 {@code ActorMailbox} 的内部类，不在此列。
 *       {@link PendingItem} / {@link PendingTask} / {@link PendingMessage} /
 *       {@link PendingActorAction} / {@link PendingActorQuery}</li>
 * </ul>
 * <p>
 * <b>三条铁律</b>（违反必然出并发问题）：
 * <ol>
 *   <li>同 actorId 内串行、跨 actor 并行 —— 但"串行"只覆盖消息体，异步回调不在其中；</li>
 *   <li>不要从查询里把 actor 自身或可变内部状态传出去（状态逃逸）；</li>
 *   <li>消息体内不要阻塞等待其它 actor 的结果（会占满并发窗口并可能互相饿死）。</li>
 * </ol>
 */
package com.zyd.game.actor.pool;

import com.zyd.game.actor.pool.internal.ActorControlPlane;
import com.zyd.game.actor.pool.internal.ActorMailbox;
import com.zyd.game.actor.pool.internal.ActorMailboxInventory;
import com.zyd.game.actor.pool.internal.ActorMailboxInventoryPort;
import com.zyd.game.actor.pool.internal.ActorManager;
import com.zyd.game.actor.pool.internal.ActorObservation;
import com.zyd.game.actor.pool.internal.ActorRecycleTriggerPolicy;
import com.zyd.game.actor.pool.internal.ActorRecycleTriggerPreset;
import com.zyd.game.actor.pool.internal.ActorRecycleTriggerState;
import com.zyd.game.actor.pool.internal.ActorRuntime;
import com.zyd.game.actor.pool.internal.ActorRuntimeDefaults;
import com.zyd.game.actor.pool.internal.ActorRuntimeFactory;
import com.zyd.game.actor.pool.internal.ActorRuntimeMailboxRecycler;
import com.zyd.game.actor.pool.internal.ActorRuntimeMailboxRecyclerPort;
import com.zyd.game.actor.pool.internal.ActorRuntimeObservability;
import com.zyd.game.actor.pool.internal.ActorRuntimeObservabilityPort;
import com.zyd.game.actor.pool.internal.ActorRuntimeSettings;
import com.zyd.game.actor.pool.internal.TypePermitGate;
import com.zyd.game.actor.pool.internal.TypePermitReporter;
import com.zyd.game.actor.pool.internal.PendingActorAction;
import com.zyd.game.actor.pool.internal.PendingActorQuery;
import com.zyd.game.actor.pool.internal.PendingItem;
import com.zyd.game.actor.pool.internal.PendingMessage;
import com.zyd.game.actor.pool.internal.PendingTask;
