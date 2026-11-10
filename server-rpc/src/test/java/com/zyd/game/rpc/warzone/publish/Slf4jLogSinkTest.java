package com.zyd.game.rpc.warzone.publish;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.junit.Test;
import org.slf4j.Logger;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.Logs;

/**
 * {@link Slf4jLogSink} 的映射与「不输出就别格式化」。
 *
 * <p>用 {@link Proxy} 冒充 {@link Logger}：真绑定的输出只能靠抓 stderr 判读，
 * 而这里要钉的两条（级别 → 哪个方法、关掉的级别不做格式化）都在<b>调用形状</b>上，抓 stderr 反而更脆。
 */
public class Slf4jLogSinkTest {

    @Test
    public void shouldMapEveryLevelToTheMatchingLoggerMethod() {
        for (LogLevel level : LogLevel.values()) {
            RecordingLogger logger = new RecordingLogger(true);
            new Slf4jLogSink(logger.proxy()).log(level, "warzone.tick", Logs.fields("decisions", 3));

            assertEquals("级别必须映射到同名方法：" + level, 1, logger.calls().size());
            assertEquals(level.name().toLowerCase(), logger.calls().get(0));
        }
    }

    @Test
    public void shouldRenderEventAndFieldsIntoOneLine() {
        RecordingLogger logger = new RecordingLogger(true);
        new Slf4jLogSink(logger.proxy()).log(LogLevel.INFO, "warzone.tick.alerts",
                Logs.fields("alerts", 2, "summary", "两期 已过截止"));

        assertEquals("字段含空格时必须加引号，否则 k=v 解析会断在这里",
                "event=warzone.tick.alerts alerts=2 summary=\"两期 已过截止\"", logger.messages().get(0));
    }

    @Test
    public void shouldNotFormatWhenLevelIsDisabled() {
        RecordingLogger logger = new RecordingLogger(false);
        ExplosiveValue value = new ExplosiveValue();
        new Slf4jLogSink(logger.proxy()).log(LogLevel.DEBUG, "warzone.tick", Logs.fields("summary", value));

        assertNull("关掉的级别不该去格式化字段（否则每轮 tick 都白付一次 toString）", value.toStringCalls);
        assertTrue("关掉的级别不该调用输出方法，实际：" + logger.calls(), logger.calls().isEmpty());
    }

    /**
     * 绑定判据的两条分支：NOP 就是「没有绑定」，任何真绑定都不是。
     *
     * <p>判据本身错了的后果很隐蔽：{@code WarZonePublishProcess} 会据此拒绝启动。
     * 判宽了（把 NOP 当成有绑定）→ 进程跑起来但日志全丢；判严了（把真绑定当成 NOP）→ 起不来。
     */
    @Test
    public void isBoundShouldRejectNopAndAcceptRealLoggers() {
        assertFalse("NOP logger 必须判成「没有绑定」",
                Slf4jLogSink.isBound(org.slf4j.helpers.NOPLogger.NOP_LOGGER));
        assertTrue("真实 logger 必须判成「有绑定」",
                Slf4jLogSink.isBound(new RecordingLogger(true).proxy()));
        assertTrue("surefire 的 test 作用域里放了 slf4j-simple，本模块用例应能看到绑定",
                Slf4jLogSink.bindingPresent());
    }

    // ------------------------------------------------------------------ 替身

    /** 记录「调了哪个输出方法、打了什么文本」；{@code enabled=false} 时模拟级别关闭。 */
    private static final class RecordingLogger implements InvocationHandler {

        private final boolean enabled;
        private final List<String> calls = Collections.synchronizedList(new ArrayList<>());
        private final List<String> messages = Collections.synchronizedList(new ArrayList<>());

        private RecordingLogger(boolean enabled) {
            this.enabled = enabled;
        }

        private Logger proxy() {
            return (Logger) Proxy.newProxyInstance(Slf4jLogSinkTest.class.getClassLoader(),
                    new Class<?>[] {Logger.class}, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            if (name.startsWith("is") && name.endsWith("Enabled")) {
                return enabled;
            }
            if (method.getReturnType() == boolean.class) {
                return false;
            }
            if (method.getReturnType() == String.class) {
                return Slf4jLogSink.LOGGER_NAME;
            }
            if (args != null && args.length == 1 && args[0] instanceof String text) {
                calls.add(name);
                messages.add(text);
            }
            return null;
        }

        private List<String> calls() {
            return List.copyOf(calls);
        }

        private List<String> messages() {
            return List.copyOf(messages);
        }
    }

    /** {@code toString} 被调用就记下来（只记，不抛 —— 抛会把「谁调的」变成异常堆栈，反而看不清）。 */
    private static final class ExplosiveValue {

        private Integer toStringCalls;

        @Override
        public String toString() {
            toStringCalls = toStringCalls == null ? 1 : toStringCalls + 1;
            return "boom";
        }
    }
}
