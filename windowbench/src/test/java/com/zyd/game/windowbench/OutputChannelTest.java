package com.zyd.game.windowbench;

import org.junit.Assume;
import org.junit.Test;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;

/**
 * 输出通道的约定要能被工具验证：<b>主源码里直写 {@code System.out} / {@code System.err} 的地方
 * 只允许是白名单里的那几个文件</b>。
 * <p>
 * 为什么需要一条用例而不是只写在约定里：约定靠人记，而“顺手加一行 {@code System.out.println}
 * 把调试信息打出来”是最容易发生、又最不容易被评审发现的改动。它的代价不是风格问题：
 * 日志会混进报告正文、报告表格被时间戳撑破对齐、诊断信息进了留底目录里的结论段 ——
 * 这些都会让“报告”和“日志”两类信息互相污染，而事后无法从文件里区分谁是谁。
 *
 * <h2>白名单（每个都有注释说明为什么不能走统一出口）</h2>
 * <ul>
 *   <li>{@code BenchLog} —— 日志设施自己坏了的时候，只能用标准错误报告这件事；</li>
 *   <li>{@code BenchRunner} —— 子进程 stdout/stderr 是<b>协议通道</b>（父进程按前缀解析）；</li>
 *   <li>{@code ClasspathLauncher} —— 启动器跑在 classpath 尚未装配的时刻，没有可用的日志设施；</li>
 *   <li>{@code ConsoleEncoding} —— 编码名非法时的提示发生在日志设施初始化<b>之前</b>。</li>
 * </ul>
 * 注意 {@code CliFailure} <b>不在</b>白名单里也不触发本用例：它通过局部变量
 * {@code PrintStream err = System.err} 输出（四段式报错，必须留在 stderr 给流水线看）。
 * 本用例检查的是“直写标准流”，不是“所有输出”—— 目的就是让这类例外必须显式写在代码里。
 */
public class OutputChannelTest {

    private static final Set<String> ALLOWED = new TreeSet<>(Set.of(
            "BenchLog.java", "BenchRunner.java", "ClasspathLauncher.java", "ConsoleEncoding.java"));

    @Test
    public void onlyWhitelistedFilesWriteToStandardStreams() throws IOException {
        Path sourceRoot = sourceRootOrSkip();

        Set<String> found = new TreeSet<>();
        for (Path file : javaSources(sourceRoot)) {
            // 按 UTF-8 宽松解码（非法字节替换成 U+FFFD）后判断：本用例只管“输出通道”，
            // 编码问题由 sourceFilesAreUtf8 单独报，避免两件事混在一条失败里。
            String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            if (text.contains("System.out.print") || text.contains("System.err.print")) {
                found.add(file.getFileName().toString());
            }
        }

        assertEquals("主源码里直写 System.out/System.err 的文件必须与白名单一致。"
                        + "新加的地方要么改成 Report（报告正文）/ BenchLog（诊断日志），"
                        + "要么在文件里写清“为什么不是漏改”并把它加进白名单。实际见: " + found,
                ALLOWED, found);
    }

    /**
     * 顺带守住源码编码：源文件必须是合法 UTF-8，<b>并且不带 BOM</b>。
     * <p>
     * 为什么放在这条用例旁边：它们防的是同一类事故 —— <b>源文件被非 UTF-8 的工具改写过</b>。
     * 实测踩到过：用 PowerShell 的 {@code Add-Content}（按控制台代码页写）往一个 Java 源文件末尾
     * 追加一行，文件立刻不再是合法 UTF-8 —— 而且<b>照样能编译</b>（乱码落在字符串字面量里），
     * 只是运行时报告的中文全变成问号。这种缺陷只有在"读回来按 UTF-8 严格解码"时才暴露。
     * <p>
     * <b>BOM 是单独一条检查，不能靠上面的解码发现</b>：BOM（{@code EF BB BF}）本身是合法 UTF-8
     * （解码成 {@code U+FEFF}），严格解码放行，但 {@code javac -encoding UTF-8} 会直接失败：
     * <pre>{@code Scripts.java:1: 错误: 非法字符: '\ufeff'}</pre>
     * 实测踩到过：用 PowerShell 的 {@code Set-Content -Encoding UTF8}
     * （Windows PowerShell 5.1 默认<b>带</b> BOM）回写一个源文件，编译就整体挂掉。
     * 更阴的是它会让"敏感性验证"给出假通过 —— 编译失败后 {@code target/classes} 里还是旧类，
     * 用例照样"全绿"，于是以为缺陷没被用例覆盖，其实是根本没编译进去。
     */
    @Test
    public void sourceFilesAreUtf8() throws IOException {
        Path sourceRoot = sourceRootOrSkip();

        CharsetDecoder strict = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        List<String> broken = new ArrayList<>();
        List<String> withBom = new ArrayList<>();
        for (Path file : javaSources(sourceRoot)) {
            byte[] bytes = Files.readAllBytes(file);
            if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF
                    && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
                withBom.add(file.getFileName().toString());
            }
            try {
                strict.reset();
                strict.decode(ByteBuffer.wrap(bytes));
            } catch (CharacterCodingException e) {
                broken.add(file.getFileName().toString());
            }
        }
        assertEquals("以下源文件不是合法 UTF-8（多半是被按平台编码改写过）："
                + "请用 UTF-8 重新保存，不要在 shell 里对源文件做文本改写。" + broken,
                List.of(), broken);
        assertEquals("以下源文件带 UTF-8 BOM，javac -encoding UTF-8 会报"
                + "\"非法字符: '\\ufeff'\" 而编译失败。用不带 BOM 的 UTF-8 重新保存"
                + "（PowerShell 请用 [System.IO.File]::WriteAllText 配 UTF8Encoding($false)）："
                + withBom, List.of(), withBom);
    }

    private static Path sourceRootOrSkip() {
        Path sourceRoot = locateSourceRoot();
        Assume.assumeTrue("找不到 src/main/java（模块目录=" + sourceRoot + "），无法检查输出通道约定",
                sourceRoot != null && Files.isDirectory(sourceRoot));
        return sourceRoot;
    }

    private static List<Path> javaSources(Path sourceRoot) throws IOException {
        try (Stream<Path> files = Files.walk(sourceRoot)) {
            return files.filter(path -> path.toString().endsWith(".java")).toList();
        }
    }

    /**
     * 定位 {@code src/main/java}：优先用本类自己的类文件位置（{@code <模块>/target/classes}），
     * 因为这让结果与“从哪个目录跑用例”无关；取不到再退回向上查找。
     */
    private static Path locateSourceRoot() {
        try {
            Path classes = Path.of(BenchLog.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Path module = classes.getParent() == null ? null : classes.getParent().getParent();
            if (module != null && Files.isDirectory(module.resolve("src/main/java"))) {
                return module.resolve("src/main/java");
            }
        } catch (URISyntaxException | RuntimeException ignored) {
            // 从 jar 加载等边缘情况：退回按工作目录向上找，不因此让用例失败。
        }
        // 定位委托给 ModuleLocator（按源码标记认模块，不按目录名）。
        Path module = ModuleLocator.locate();
        Path candidate = module.resolve("src/main/java");
        return Files.isDirectory(candidate) ? candidate : null;
    }
}
