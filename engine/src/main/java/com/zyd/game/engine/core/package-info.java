/**
 * 服务器启动/关闭骨架：命令链、生命周期阶段、启动闸门，以及启动期的几个命令。
 *
 * <p>
 * <b>内容</b>：
 * <ul>
 * <li>{@link com.zyd.game.engine.core.ListCommand} —— 命令链本体（契约基类
 * {@code Command} 与阶段枚举 {@code LifecycleStage} 已搬到
 * {@code com.zyd.game.engine.api.core}，见下）；</li>
 * <li>{@link com.zyd.game.engine.core.StartAttemptGate}（一个引擎实例最多启动一次）与
 * {@link com.zyd.game.engine.core.RuntimeStatusFileCommand}（只写 pid/port 状态文件，
 * 不以工作区目录承担实例互斥；跨进程端口冲突由传输层 bind 负责）；</li>
 * <li>{@link com.zyd.game.engine.core.LoggingCommand}（校验日志框架 + 装未捕获异常处理器）、
 * {@link com.zyd.game.engine.core.StartupBanner}（启动/关闭横幅）、
 * {@link com.zyd.game.engine.core.ThreadUsageTracker}（线程规模汇总）、
 * {@link com.zyd.game.engine.core.StatusFileWriter}（端口与 PID 写状态文件）。</li>
 * </ul>
 *
 * <p>
 * <b>契约侧已搬到 engine-api</b>：{@code Command} 与 {@code LifecycleStage} 在
 * {@code com.zyd.game.engine.api.core} —— 它们定义"启动与关闭顺序的唯一来源"，
 * 而业务扩展基类 {@code api.extension.Extension} 继承 {@code Command}，
 * 所以契约必须对"只想写扩展"的消费方可见。本包只留命令链与具体命令。
 *
 * <p>
 * <b>依赖方向是单向的</b>：{@code core -> log}（打日志）、{@code core -> util}
 * （{@code StatusFileWriter} 用 {@code RuntimeUtil}）。
 * <b>本包不依赖门面包</b>：{@code Command} / {@code ListCommand} / {@code StartAttemptGate}
 * 的 javadoc 提到 {@code GameServerEngine} 时写成全限定名，就是为了不加这条边。
 * <p>
 * <b>过去对 {@code config} 的反向依赖已于 2026-10-12 断掉</b>：{@code RuntimeStatusFileCommand}
 * （其前身为 {@code AvoidMultipleStartup}）与 {@code StatusFileWriter} 原本各拿一个 {@code EngineConfig}，
 * 其实只用到<b>端口</b>与
 * <b>工作区目录</b>两个值 —— 改成构造期按值注入后，依赖只剩 {@code config -> core}
 * （{@code EngineConfig} 自己是个 {@code Command}），这两个类也不再需要知道"配置从哪来"。
 * <b>新增任何双向边都会被 {@code PackageStructureTest} 拦住</b>。
 *
 * <p>
 * <b>并发约定</b>：{@code Command} 用 {@code AtomicBoolean} 保证 execute / rollback
 * 各只生效一次；{@code StartAttemptGate} <b>不是</b>线程安全的，由
 * {@code GameServerEngine.mainLock} 保护。
 */
package com.zyd.game.engine.core;
