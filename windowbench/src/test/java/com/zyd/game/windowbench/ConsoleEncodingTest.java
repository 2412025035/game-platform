package com.zyd.game.windowbench;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * 控制台编码统一的回归。
 * <p>
 * 守三件事：
 * <ol>
 *   <li>默认把标准输出/错误统一成 UTF-8 —— 这修的是"启动器自己的中文乱码"
 *       （它给子进程传了 {@code -Dstdout.encoding=UTF-8}，自己却用平台编码，
 *       实测复现过 {@code [launcher] ģʽ = single}）；</li>
 *   <li>环境显式声明时<b>按环境</b>（例如在 GBK 的 cmd.exe 里跑要能覆盖）——
 *       这就是"统一 UTF-8"与"根据输出环境调整"之间的接口；</li>
 *   <li>已经是对的编码时<b>不换流</b>：换流会改变 {@code System.out} 的身份，
 *       而 {@code RunRecorder} 会捕获它做 tee，凭空替换会让已建立的引用失效。</li>
 * </ol>
 */
public class ConsoleEncodingTest {

    @Test
    public void defaultShouldUnifyConsoleOnUtf8() {
        withCleanProperties(() -> {
            Charset applied = ConsoleEncoding.apply();
            assertEquals(StandardCharsets.UTF_8, applied);
            assertEquals("标准输出必须是 UTF-8", StandardCharsets.UTF_8, System.out.charset());
            assertEquals("标准错误必须是 UTF-8", StandardCharsets.UTF_8, System.err.charset());
        });
    }

    @Test
    public void platformDefaultMustNotBeMistakenForExplicitOverride() {
        // 这是探针实测出来的真 bug：JEP 400 会把 stdout.encoding 默认填成平台编码
        // （中文 Windows 上 native.encoding=GBK，stdout.encoding 也是 GBK）。
        // 第一版"属性存在就听它的"因此等于"永远听平台编码"，APPLIED=GBK，输出照样乱码。
        String nativeEncoding = System.getProperty("native.encoding");
        org.junit.Assume.assumeTrue("需要 JDK 17+ 的 native.encoding 才能复现这台机器的情况",
                nativeEncoding != null && !nativeEncoding.isBlank());
        withCleanProperties(() -> {
            System.setProperty(ConsoleEncoding.STDOUT_PROPERTY, nativeEncoding);
            assertEquals("平台默认值不算显式声明，仍要统一成 UTF-8",
                    StandardCharsets.UTF_8, ConsoleEncoding.apply());
            assertEquals(StandardCharsets.UTF_8, System.out.charset());
        });
    }

    @Test
    public void explicitModulePropertyShouldWin() {
        withCleanProperties(() -> {
            Charset gbk = Charset.forName("GBK");
            System.setProperty(ConsoleEncoding.EXPLICIT_PROPERTY, "GBK");
            assertEquals("显式覆盖优先（在 GBK 终端里就靠它）", gbk, ConsoleEncoding.apply());
            assertEquals(gbk, System.out.charset());
        });
    }

    @Test
    public void declaredEncodingDifferentFromNativeShouldBeHonored() {
        withCleanProperties(() -> {
            // 与平台默认不同的声明 → 判定为"外部环境特意设的"，尊重它
            System.setProperty(ConsoleEncoding.STDOUT_PROPERTY, "UTF-16");
            assertEquals(Charset.forName("UTF-16"), ConsoleEncoding.apply());
        });
    }

    @Test
    public void alreadyCorrectStreamMustNotBeReplaced() {
        withCleanProperties(() -> {
            ConsoleEncoding.apply();
            PrintStream first = System.out;
            ConsoleEncoding.apply();
            assertSame("编码已经正确就不要替换流（RunRecorder 捕获的是这个引用）", first, System.out);
        });
    }

    @Test
    public void invalidEncodingNameShouldFallBackToUtf8() {
        withCleanProperties(() -> {
            System.setProperty(ConsoleEncoding.STDOUT_PROPERTY, "NO-SUCH-CHARSET");
            assertEquals("非法编码名不能让整个工具起不来", StandardCharsets.UTF_8, ConsoleEncoding.apply());
            assertEquals(StandardCharsets.UTF_8, System.out.charset());
        });
    }

    @Test
    public void replacingStreamMustWrapPreviousStreamInsteadOfBypassingIt() {
        // 回归：不能直接写 FileDescriptor.out/err。那会绕过外层包装（Surefire 的转发流、
        // 测试/日志捕获流等），在 forked JVM 里污染事件通道（Corrupted channel）。
        withCleanProperties(() -> {
            ByteArrayOutputStream capturedOut = new ByteArrayOutputStream();
            ByteArrayOutputStream capturedErr = new ByteArrayOutputStream();
            System.setOut(new PrintStream(capturedOut, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(capturedErr, true, StandardCharsets.UTF_8));
            System.setProperty(ConsoleEncoding.EXPLICIT_PROPERTY, "GBK");

            ConsoleEncoding.apply();
            System.out.print("中文");
            System.out.flush();

            String out = capturedOut.toString(Charset.forName("GBK"));
            assertTrue("换流后输出必须仍经过原来的流，而不是直写原生 fd: " + out,
                    out.contains("中文"));
            assertTrue("重设说明也必须经过原来的流: " + out, out.contains("已按 GBK 重设"));
            assertTrue("错误流同样必须包装旧流: " + capturedErr.toString(Charset.forName("GBK")),
                    capturedErr.toString(Charset.forName("GBK")).contains("已按 GBK 重设"));
            assertEquals(Charset.forName("GBK"), System.out.charset());
        });
    }

    /**
     * 每个用例都在干净的系统属性下跑，结束后把属性和<b>真流</b>都还回去 ——
     * 否则会把其它用例的输出弄乱（这些用例直接改 System.out/err）。
     */
    private static void withCleanProperties(Runnable body) {
        PrintStream out = System.out;
        PrintStream err = System.err;
        String outProperty = System.getProperty(ConsoleEncoding.STDOUT_PROPERTY);
        String errProperty = System.getProperty(ConsoleEncoding.STDERR_PROPERTY);
        String explicit = System.getProperty(ConsoleEncoding.EXPLICIT_PROPERTY);
        try {
            System.clearProperty(ConsoleEncoding.STDOUT_PROPERTY);
            System.clearProperty(ConsoleEncoding.STDERR_PROPERTY);
            System.clearProperty(ConsoleEncoding.EXPLICIT_PROPERTY);
            body.run();
        } finally {
            restore(ConsoleEncoding.STDOUT_PROPERTY, outProperty);
            restore(ConsoleEncoding.STDERR_PROPERTY, errProperty);
            restore(ConsoleEncoding.EXPLICIT_PROPERTY, explicit);
            System.setOut(out);
            System.setErr(err);
        }
    }

    private static void restore(String property, String value) {
        if (value == null) {
            System.clearProperty(property);
        } else {
            System.setProperty(property, value);
        }
    }
}
