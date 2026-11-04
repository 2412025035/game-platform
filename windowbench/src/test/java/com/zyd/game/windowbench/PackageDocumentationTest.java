package com.zyd.game.windowbench;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 结构守卫：{@code src/main/java} 下每个「含 Java 源码的包」都必须有 {@code package-info.java}。
 *
 * <h2>为什么需要它</h2>
 * <p>
 * 包职责只写在 README 与作者脑子里时，包会慢慢长成「什么都往里放」。本模块 2026-10-26 之前
 * 11 个包<b>一个</b> package-info 都没有（原版也没有），于是「{@code fleet} 为什么不能依赖
 * {@code cli}」「{@code client} 为什么不能引 engine」这类边界只能靠口头传承。
 * 补文档是一次性的，<b>守住</b>才是这条用例的作用：新增包时忘了写，这里直接失败。
 *
 * <h2>判据</h2>
 * <p>
 * 「含 Java 源码的目录」= 该目录下至少有一个 {@code .java}（不含 {@code package-info.java} 自己），
 * 且位于本模块的命名空间 {@code com/zyd/game/windowbench} 下。
 * 模块根（{@code src/main/java}）不算包 —— 那里放的是 {@code module-info.java}；
 * 命名空间之外（例如生成器默认的 {@code com.example}）也不管 —— 那是使用者的示例适配器。
 *
 * <h2>并发约定</h2>
 * <p>
 * 只读文件系统，无共享状态；JUnit 默认单线程执行本类。
 */
public class PackageDocumentationTest {

    /** 本模块自己的命名空间（相对 {@code src/main/java}，用 {@code /} 分隔）。 */
    private static final String OWN_NAMESPACE = "com/zyd/game/windowbench";

    @Test
    public void everyPackageHasPackageInfo() throws IOException {
        Path sourceRoot = locateSourceRoot();
        List<String> missing = new ArrayList<String>();
        List<Path> packages = new ArrayList<Path>();

        try (Stream<Path> walk = Files.walk(sourceRoot)) {
            for (Path dir : (Iterable<Path>) walk.filter(Files::isDirectory)::iterator) {
                if (dir.equals(sourceRoot) || !containsJavaSource(dir)) {
                    continue;
                }
                String relative = sourceRoot.relativize(dir).toString().replace(File.separatorChar, '/');
                // 只管本模块自己的命名空间：tools/GenerateAdapterSkeleton 默认生成 com.example.*
                // （使用者的示例适配器），要求它带包文档只会制造噪音。
                if (!relative.startsWith(OWN_NAMESPACE)) {
                    continue;
                }
                packages.add(dir);
                if (!Files.isRegularFile(dir.resolve("package-info.java"))) {
                    missing.add(relative);
                }
            }
        }

        // 先断言「确实扫到了包」：路径判断写错时 missing 会是空集合，那样这条用例会假绿。
        assertTrue("没有扫到任何包，说明源码根定位错了: " + sourceRoot, packages.size() >= 10);
        if (!missing.isEmpty()) {
            Collections.sort(missing);
            StringBuilder sb = new StringBuilder("这些包缺少 package-info.java（写清定位 / 依赖方向 / 并发约定 / 边界）：");
            for (String pkg : missing) {
                sb.append(System.lineSeparator()).append("  ").append(pkg);
            }
            fail(sb.toString());
        }
    }

    private static boolean containsJavaSource(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.anyMatch(p -> p.getFileName().toString().endsWith(".java")
                    && !p.getFileName().toString().equals("package-info.java")
                    && Files.isRegularFile(p));
        }
    }

    /** 从 {@code user.dir} 向上找含 {@code src/main/java} 的模块根（surefire 的 basedir 就是模块根）。 */
    private static Path locateSourceRoot() {
        File dir = new File(System.getProperty("user.dir")).getAbsoluteFile();
        while (dir != null) {
            File candidate = new File(dir, "src/main/java");
            if (candidate.isDirectory()) {
                return candidate.toPath();
            }
            dir = dir.getParentFile();
        }
        throw new IllegalStateException("找不到 src/main/java：从 " + System.getProperty("user.dir") + " 向上没找到");
    }
}
