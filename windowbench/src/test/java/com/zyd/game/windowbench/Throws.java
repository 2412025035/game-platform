package com.zyd.game.windowbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

/**
 * JUnit 4.12 兼容的 {@code assertThrows}。
 * <p>
 * <b>为什么需要它</b>：{@code org.junit.Assert.assertThrows} 是 JUnit <b>4.13</b> 才有的，
 * 而本工程父 pom 的 {@code dependencyManagement} 把 {@code junit} 钉在 <b>4.12</b>
 * （{@code server/pom.xml}）。于是"在 IDE 里能编译"和"用 Maven 能编译"会得出不同结论：
 * <ul>
 *   <li>IDE / 手工拼的 classpath 上恰好先命中了 4.13.2（本模块没声明 junit，版本由传递依赖决定），
 *       于是 {@code assertThrows} 能解析；</li>
 *   <li>{@code mvn package} 走 dependencyManagement → 4.12 → {@code 找不到符号: 静态 assertThrows}，
 *       整个模块的测试编译失败。</li>
 * </ul>
 * 实测踩到：{@code mvn package} 在 {@code 上游基础框架工程} 上就断了，而本地"手工 classpath 跑用例全绿"
 * 完全看不出来。所以这里自己实现一份，并把所有用例的静态导入指到本类 ——
 * <b>版本换回 4.13 也不会坏</b>（签名与 JUnit 一致），换到 4.12 也能编。
 *
 * <h2>语义与 JUnit 4.13 的 {@code assertThrows} 一致</h2>
 * <ul>
 *   <li>抛出的异常类型<b>不匹配</b>时：把原异常重新抛出（不是吞掉），失败信息里带上实际类型；</li>
 *   <li>根本没抛时：{@code fail()}，并把"期望抛什么"写进信息；</li>
 *   <li>返回捕获到的异常，便于断言它的 message（原用例大量依赖这一点）。</li>
 * </ul>
 * 这三条都要有：少了第一条，"抛了别的异常"会被误判成通过。
 */
public final class Throws {

    private Throws() {
    }

    /**
     * 可抛任意异常的无参动作（JUnit 4.12 没有 {@code ThrowingRunnable}，它也是 4.13 才加的）。
     */
    @FunctionalInterface
    public interface Executable {
        void execute() throws Throwable;
    }

    /**
     * 断言动作抛出指定类型的异常，返回它。
     */
    public static <T extends Throwable> T assertThrows(Class<T> expected, Executable executable) {
        return assertThrows(null, expected, executable);
    }

    /**
     * 断言动作抛出指定类型的异常，返回它（带自定义失败信息）。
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
            // 类型不符必须抛出去，不能 fail：原异常往往带着真正的现场（堆栈），
            // 而 fail 只会留下"期望 X 实际 Y"这一行，定位时反而丢信息。
            assertEquals(prefix + "抛出的异常类型不符（期望 " + expected.getName()
                    + "，实际 " + actual.getClass().getName() + "）", expected, actual.getClass());
            throw new AssertionError(prefix + "不可达分支", actual);
        }
        fail(prefix + "期望抛出 " + expected.getName() + "，但什么都没抛");
        return null;   // fail 已抛，这里只为编译
    }
}
