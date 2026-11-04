package com.zyd.game.engine.api.log;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 引擎的日志出口：三个预定义的 Logger 实例，以及「日志框架是否可用」的校验。
 *
 * <p>
 * <b>定位</b>：本模块的<b>最低层</b> —— 只依赖 slf4j 门面，不依赖本模块的任何其它包。
 * 这条约束是我 2026-10-10 拆包时定下的：日志出口若反向依赖上层，就必然形成包级循环。
 * 具体地说，上一版本类 {@code extends Command}（{@code core} 包），而 {@code core.Command}
 * 自己出错时又要打日志 —— 两者同属一个包时看不出来，一拆包就是 {@code log <-> core}。
 * 所以这里我只留「打日志」；「什么时候校验日志可用」是生命周期动作，我挪到了
 * {@code core.LoggingCommand}（在 engine 运行时模块）。
 *
 * <p>
 * <b>日志器名（改日志配置前必读）</b>：三个名字是 {@value #LOGGER_NAME_PREFIX} 加后缀，
 * 即 {@code com.zyd.game.engine.default} / {@code .shutdown} / {@code .monitor}。
 * 我把名字<b>写死成常量</b>，不按「本类所在包名」推导：推导的写法下，把本类挪到别的包
 * 日志器名就会跟着变，而消费方的 log4j2.xml / logback.xml 是<b>按日志器名</b>匹配的 ——
 * 现象是「挪包之后这些日志静默落到 root 的默认级别上」，而配置文件看起来一切正常
 * （actor 模块抽出时踩过同一坑，见其 {@code ActorLog}）。
 *
 * <p>
 * <b>并发约定</b>：三个 Logger 是不可变静态常量；{@link #ensureInit()} 只读。
 * {@link #installDefaultUncaughtExceptionHandler()} 会改 JVM 级状态
 * （{@code Thread.setDefaultUncaughtExceptionHandler}），只应在启动期由
 * {@code LoggingCommand} 调用一次 —— 我不用「先判断有没有装过」来防重入，
 * 因为那需要一个额外的可变静态字段，而 JVM 这个 API 本来就是「后装覆盖先装」的语义。
 */
public final class EngineLogger {

    /**
     * 日志器名前缀。我写死它的原因见类注释：一旦按包名推导，挪包就会静默改变日志配置的匹配结果。
     */
    public static final String LOGGER_NAME_PREFIX = "com.zyd.game.engine";

    /** 通用日志。我把业务/生命周期的主线日志都放这里，便于一个 appender 全收。 */
    public static final Logger defaultLog = LoggerFactory.getLogger(LOGGER_NAME_PREFIX + ".default");
    /** 关闭流程专用日志。我单列它，是因为关服日志要能单独落盘（排查"卡在哪一步"）。 */
    public static final Logger shutdownLog = LoggerFactory.getLogger(LOGGER_NAME_PREFIX + ".shutdown");
    /** 监控专用日志。我单列它，好让监控的周期输出不污染主线日志。 */
    public static final Logger monitorLog = LoggerFactory.getLogger(LOGGER_NAME_PREFIX + ".monitor");

    private EngineLogger() {
    }

    /**
     * 校验日志框架已就绪，未就绪则抛异常终止启动。
     *
     * <p>
     * <b>判据与它的局限</b>：没有 API 能直接问「日志初始化成功了吗」，所以我用
     * {@link #defaultLog}{@code .isErrorEnabled()} 当判据 —— 把 root 的级别配成
     * 连 ERROR 都不输出时，本方法会误报失败。这是我刻意的取舍：宁可「配得太安静」时
     * 启动失败，也不要带着一个什么都不输出的日志跑起来 —— 后者会让后面每一次故障
     * 都变成「没有任何线索」，代价远大于一次误报。
     *
     * @throws RuntimeException 日志框架未就绪
     */
    public static void ensureInit() {
        if (defaultLog.isErrorEnabled()) {
            return;
        }
        throw new RuntimeException("Init Engine Logger fail!");
    }

    /**
     * 装上全局未捕获异常处理器。
     *
     * <p>
     * 没有它时，线程因未捕获异常退出是<b>静默</b>的：日志里什么都看不到，
     * 只表现为「某个组件不再工作」。我装它就是为了把这条静默路径变成一条可见的堆栈。
     */
    public static void installDefaultUncaughtExceptionHandler() {
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread t, Throwable e) {
                EngineLogger.defaultLog.error("Uncaught Throwable!", e);
            }
        });
    }

    /**
     * 打一行「已为某用途启动 N 个线程」。
     * <p>
     * 我把它做成一个方法而不是各处手写日志，是因为「线程数」这个数字只在启动汇总处有意义：
     * 散着写会让同一批线程在日志里出现多次，读的人以为起了更多。
     *
     * @param threadNum 线程数
     * @param purpose   用途，写进日志正文
     */
    public static void printStartThreadInfo(int threadNum, String purpose) {
        EngineLogger.defaultLog.info("<EngineLogger> start {} thread(s) for {}", threadNum, purpose);
    }
}