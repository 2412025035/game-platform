/**
 * 日志出口与日志链路：{@link com.zyd.game.engine.api.log.EngineLogger}（我预定义的三个 Logger 实例，
 * 以及"日志框架是否可用"的校验）与 {@link com.zyd.game.engine.api.log.LogContext}
 * （链路字段 traceId / sessionKey / msgType，跨线程传播）。
 *
 * <p>
 * <b>定位</b>：本模块的<b>最低层</b>，只依赖 slf4j 门面，不依赖本模块的任何其它包。
 *
 * <p>
 * <b>为什么"日志初始化"不在这个包里</b>：{@code EngineLogger} 曾经 {@code extends Command}
 * （那时两者同在 {@code core}），而 {@code core.Command} 自己回滚失败时又要打日志 ——
 * 同一个包时看不出来，一拆包就是 {@code log <-> core} 的包级循环。现在的分工是：
 * "打日志"留在这里，"什么时候校验日志可用"是
 * {@code core.LoggingCommand}（在 engine 运行时模块）。依赖变成单向的 {@code core -> log}。
 *
 * <p>
 * <b>日志器名（改日志配置前必读）</b>：{@code com.zyd.game.engine.default} /
 * {@code .shutdown} / {@code .monitor}。名字<b>写死成常量</b>，不按"本类所在包名"推导 ——
 * 否则把本类挪到别的包，日志器名会跟着变，而消费方的 log4j2.xml / logback.xml 是
 * <b>按日志器名</b>匹配的，现象是"挪包之后这些日志静默落到 root 的默认级别"。
 * 同理，{@code LogContext} 的三个<b>字段名</b>也是消费方 layout 按名取值的契约。
 */
package com.zyd.game.engine.api.log;