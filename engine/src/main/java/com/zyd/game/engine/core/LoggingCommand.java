package com.zyd.game.engine.core;

import com.zyd.game.engine.api.core.Command;
import com.zyd.game.engine.api.core.LifecycleStage;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.log.LogContext;

/**
 * 日志初始化命令：启动时校验日志框架可用，并装上全局未捕获异常处理器。
 *
 * <p>
 * <b>为什么单独一个类，而不是让 {@code EngineLogger} 自己继承 {@link Command}</b>：
 * 日志出口必须在最低层（{@code util} / {@code config} / {@code core} 都要打日志），
 * 而 {@link Command} 在 {@code core}。两者合在一个类，一拆包就是
 * {@code log -> core}（继承）与 {@code core -> log}（Command 出错要打日志）的双向依赖，
 * 也就是包级循环。拆分之后依赖是单向的：{@code core -> log}。
 *
 * <p>
 * <b>阶段</b>：{@link LifecycleStage#LOGGING} —— 必须排在所有会打日志的命令之前，
 * 否则那些命令的失败信息会丢在一个还没校验过的日志框架上。
 *
 * <p>
 * <b>单次语义</b>：继承 {@link Command}，因此 execute / rollback 各自只生效一次；
 * 本类自身没有可回滚的状态（只改了 JVM 级的未捕获异常处理器，且不还原）。
 */
public class LoggingCommand extends Command {

    @Override
    public LifecycleStage stage() {
        return LifecycleStage.LOGGING;
    }

    @Override
    protected void _executeOnce() throws Throwable {
        EngineLogger.ensureInit();
        EngineLogger.installDefaultUncaughtExceptionHandler();
        warnIfLogContextCannotBeCollected();
        warnIfTraceDisabled();
    }

    /**
     * traceId 开关只由系统属性控制（见 {@link LogContext#TRACE_ENABLED_PROPERTY}）。
     * 关闭后 {@code LogContext} 不再生成/传播链路字段，线上排查会失去 traceId；
     * 启动期必须显式打出当前状态，避免"日志突然没有 traceId"变成静默故障。
     */
    private void warnIfTraceDisabled() {
        if (!LogContext.isTraceEnabled()) {
            EngineLogger.defaultLog.warn("<LoggingCommand> {} = false：已关闭 LogContext traceId 生成与跨线程传播"
                            + "（热路径零分配模式）。仅适用于压测 / 纯高吞吐部署；线上排查需要 traceId 时请移除该开关并重启。",
                    LogContext.TRACE_ENABLED_PROPERTY);
        }
    }

    /**
     * 检查 MDC 镜像是否可用，不可用就报一条 WARN。
     *
     * <p>
     * <b>为什么需要这条告警</b>：{@code LogContext} 的字段是给日志收集端按
     * {@code %X{traceId}} 之类取的，而"取不到"是<b>静默</b>的 —— 日志照常输出，
     * 只是字段全空，看起来像"引擎没打字段"。实测 {@code slf4j-simple}（用例的绑定）
     * 提供 {@code NOPMDCAdapter}，就是这种情况。启动期说一次，省得在收集端排查半天。
     *
     * <p>
     * <b>注意它不是失败</b>：进程内的链路关联（{@code LogContext.get}）不依赖 MDC，
     * 照样完整。所以这里只 WARN，不抛异常、不阻断启动。
     */
    private void warnIfLogContextCannotBeCollected() {
        if (LogContext.isMdcMirrorUsable()) {
            return;
        }
        EngineLogger.defaultLog.warn("<LoggingCommand> MDC 不可用（当前绑定很可能是 slf4j-simple 的 "
                + "NOPMDCAdapter）：日志收集端按 %X{traceId} / %X{sessionKey} / %X{msgType} 取不到链路字段。"
                + "进程内的链路关联不受影响；要让收集端取到字段，请换用 log4j2 / logback 绑定。");
    }

    @Override
    protected void _rollbackOnce() {
        // 无可回滚状态：日志器与未捕获异常处理器都是进程级的，且还原没有意义
    }
}
