package com.zyd.game.actor.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

/**
 * JUnit 4.12 兼容的 {@code assertThrows}。我自己实现一份，是因为父 pom 把 junit 钉在 4.12。
 * <p>
 * <b>为什么需要它</b>：{@code org.junit.Assert.assertThrows} 是 JUnit <b>4.13</b> 才有的，
 * 而本工程父 pom 的 {@code dependencyManagement} 把 {@code junit} 钉在 <b>4.12</b>
 * （{@code game-platform/pom.xml} 的 {@code junit.version}；这份用例是从 {@code 上游基础框架工程} 迁过来的，
 * 那边同样钉 4.12）。用 {@code assertThrows} 的直接后果是
 * {@code mvn package} 在本模块<b>测试编译阶段</b>就失败：
 * <pre>{@code ActorRuntimeConfigModuleOverrideTest.java:[10,1] 找不到符号: 静态 assertThrows}</pre>
 * 而"在 IDE 里跑用例全绿"完全看不出来 —— 手工拼的 classpath 上先命中了 4.13.2。
 * <p>
 * 所以这里自己实现一份，用例的静态导入指到本类：<b>4.12 与 4.13 都能编</b>
 * （签名与 JUnit 4.13 的 {@code assertThrows} 一致）。
 *
 * <h2>语义与 JUnit 4.13 一致</h2>
 * <ul>
 *   <li>抛出类型<b>不匹配</b>：按"类型不符"断言失败（信息里带实际类型），而不是静默通过；</li>
 *   <li>根本没抛：{@code fail()}，信息里写清期望什么；</li>
 *   <li>返回捕获到的异常，便于继续断言 message。</li>
 * </ul>
 */
public final class Throws {

    private Throws() {
    }

    /**
     * 可抛任意异常的无参动作。JUnit 4.12 没有 {@code ThrowingRunnable}，所以我在这里补一个。
     */
    @FunctionalInterface
    public interface Executable {
        void execute() throws Throwable;
    }

    /**
     * 断言动作抛出指定类型的异常并返回它。我让调用方能继续断言 message，而不是只能断言"抛了"。
     */
    public static <T extends Throwable> T assertThrows(Class<T> expected, Executable executable) {
        return assertThrows(null, expected, executable);
    }

    /**
     * 同上，但允许带自定义失败信息。我加这个重载，是因为"抛错类型"和"抛错原因"常常要分开说清。
     *
     * @param message 失败信息前缀；{@code null} 表示用默认信息
     */
    public static <T extends Throwable> T assertThrows(String message, Class<T> expected,
                                                       Executable executable) {
        String prefix = message == null ? "" : message + " —— ";
        try {
            executable.execute();
        } catch (Throwable actual) {
            if (expected.isInstance(actual)) {
                return expected.cast(actual);
            }
            assertEquals(prefix + "抛出的异常类型不符（期望 " + expected.getName()
                    + "，实际 " + actual.getClass().getName() + "）", expected, actual.getClass());
            throw new AssertionError(prefix + "不可达分支", actual);
        }
        fail(prefix + "期望抛出 " + expected.getName() + "，但什么都没抛");
        return null;   // fail 已抛，这里只为编译
    }
}