package com.zyd.game.windowbench;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 失败提示的回归：异常要能翻译成"是什么 / 在哪 / 怎么调整"。
 * <p>
 * 由来：IDE 里点 Run 跑 {@code SingleRunMain} 只打出"失败: 1 > 0"（框架/JDK 的原始条件文本），
 * 既不知道哪一行抛的，也不知道该改什么。这一组用例把"提示必须指向正确的方向"钉住 ——
 * 尤其是<b>不能把压测端自己的缺陷说成"参数不合法"</b>，
 * 那会把排查方向带偏（实测就发生过：真因是 {@code Arrays.copyOfRange(args, 1, 0)} 的用法错误）。
 */
public class CliFailureTest {

    /** 模拟"JDK 内部抛错、调用方是压测端"的场景（就是那次 copyOfRange 事故的形状）。 */
    private static IllegalArgumentException jdkFrameFailure() {
        IllegalArgumentException failure = new IllegalArgumentException("1 > 0");
        failure.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("java.util.Arrays", "copyOfRange", "Arrays.java", 3804),
                new StackTraceElement("com.zyd.game.windowbench.cli.SingleRunMain",
                        "run", "SingleRunMain.java", 94),
        });
        return failure;
    }

    @Test
    public void jdkInternalFailureFromOurCodeMustBeReportedAsHarnessBug() {
        String hint = CliFailure.hintFor(jdkFrameFailure(), "1 > 0");
        assertTrue("必须说清这不是参数问题: " + hint,
                hint.contains("压测端自己的缺陷") || hint.contains("不是你的参数问题"));
        assertFalse("不能把压测端的缺陷说成参数不合法: " + hint, hint.contains("用 --help 核对选项名"));
    }

    @Test
    public void locationMustPointAtOurOwnFrameNotTheJdkOne() {
        String location = CliFailure.location(jdkFrameFailure(), jdkFrameFailure());
        assertTrue("定位要指向压测端那一帧（JDK 帧对定位没帮助）: " + location,
                location.contains("SingleRunMain.run"));
        assertTrue("要带文件名与行号，便于直接跳过去: " + location, location.contains("SingleRunMain.java:94"));
    }

    /** 框架前置校验的原始条件文本（没有调用方帧时也不能说成"参数不合法"）。 */
    @Test
    public void frameworkPreconditionTextShouldBeRecognized() {
        IllegalArgumentException failure = new IllegalArgumentException("window < actors");
        failure.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("com.zyd.game.actor.ActorRuntime", "slice",
                        "ActorRuntime.java", 10),
        });
        String hint = CliFailure.hintFor(failure, "window < actors");
        assertTrue("要指出这是框架前置校验并给出校验点: " + hint,
                hint.contains("前置校验") && hint.contains("Preconditions"));
    }

    @Test
    public void unknownOptionValueShouldSuggestCheckingParameters() {
        IllegalArgumentException failure = new IllegalArgumentException("未知档位: NOPE（可用 CRITICAL / NORMAL / BEST_EFFORT）");
        failure.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("com.zyd.game.windowbench.Options", "profileOf", "Options.java", 129),
        });
        String hint = CliFailure.hintFor(failure, failure.getMessage());
        assertTrue("参数值错误要指向参数本身与 --help: " + hint, hint.contains("--help"));
    }

    @Test
    public void missingClassShouldSuggestClasspath() {
        NoClassDefFoundError failure = new NoClassDefFoundError("com/zyd/game/actor/ActorManager");
        String hint = CliFailure.hintFor(failure, failure.getMessage());
        assertTrue("缺类要指向 classpath 与构建: " + hint, hint.contains("classpath"));
    }

    @Test
    public void plainRuntimeFailureShouldFallBackToReadingTheLocation() {
        RuntimeException failure = new RuntimeException("something odd");
        failure.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("com.zyd.game.windowbench.Foo", "bar", "Foo.java", 1),
        });
        String hint = CliFailure.hintFor(failure, failure.getMessage());
        assertTrue("兜底提示要给出下一步（看定位 / 取完整栈）: " + hint,
                hint.contains("定位") || hint.contains(CliFailure.STACKTRACE_PROPERTY));
    }
}
