package com.zyd.game.windowbench;

import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/**
 * 发行包布局定位的回归（{@link DistributionLayout}）。
 * <p>
 * 守的是一件事：<b>这个工具拷到别的机器（通常是 Linux）上、没有仓库时还能找到 proto 产物</b>。
 * 原来只有"从当前工作目录逐级向上找仓库"一条路，发行包里必然失效。
 * <p>
 * 用<b>合成的目录树</b>测而不是打一个真发行包：真包依赖 Maven assembly 跑完，
 * 那样这条用例会变成"Maven 能不能用"的测试，而且失败时看不出是布局推错还是打包出错。
 * 合成树能把"bin / lib / target/classes 三种位置分别推出哪个根"逐个钉死。
 * <p>
 * 三种位置都必须对，因为同一个类会以三种形态被加载：
 * <ul>
 *   <li>{@code <root>/bin} —— 发行包（assembly 的 fileSet 输出目录）；</li>
 *   <li>{@code <root>/lib/xxx.jar} —— 若哪天改成打成 jar；</li>
 *   <li>{@code <root>/target/classes} —— IDE / Maven 开发布局。</li>
 * </ul>
 */
public class DistributionLayoutTest {

    /**
     * 发行包布局：本类在 {@code <root>/bin} 下 → 根是 {@code <root>}。
     */
    @Test
    public void rootIsParentOfBinDirectory() throws Exception {
        Path root = Files.createTempDirectory("wb-dist-bin-");
        try {
            Path bin = Files.createDirectories(root.resolve("bin"));
            assertEquals("bin 的父目录就是发行根", root, DistributionLayout.rootOf(bin));
        } finally {
            deleteQuietly(root);
        }
    }

    /**
     * 打成 jar 的布局：本类在 {@code <root>/lib/x.jar} → 根是 {@code <root>}。
     */
    @Test
    public void rootIsGrandParentOfJarInLib() throws Exception {
        Path root = Files.createTempDirectory("wb-dist-jar-");
        try {
            Path lib = Files.createDirectories(root.resolve("lib"));
            Path jar = Files.createFile(lib.resolve("windowbench.jar"));
            assertEquals("jar 在 lib/ 下 → 根是 lib 的父目录", root, DistributionLayout.rootOf(jar));
        } finally {
            deleteQuietly(root);
        }
    }

    /**
     * 开发布局：本类在 {@code <module>/target/classes} → 根是 {@code <module>/target}。
     * <p>
     * 这条不是"发行包要用的"，而是保证同一段代码在 IDE 里也不会指错地方 ——
     * 指错了会让 {@code -D} 覆盖变成唯一可行路径，而使用者往往不知道要加。
     */
    @Test
    public void rootIsParentOfClassesDirectory() throws Exception {
        Path module = Files.createTempDirectory("wb-dev-");
        try {
            Path classes = Files.createDirectories(module.resolve("target").resolve("classes"));
            assertEquals(module.resolve("target"), DistributionLayout.rootOf(classes));
        } finally {
            deleteQuietly(module);
        }
    }

    /**
     * 认不出来的位置必须返回 {@code null}（让调用方回退），不能瞎猜一个根。
     * <p>
     * 猜错的后果比返回 null 严重得多：会去找一个不存在的 {@code proto/} 然后静默跳过，
     * 最后报"找不到描述符集合"，而人看到的是"我明明放了 proto/"。
     */
    @Test
    public void unknownLocationYieldsNoRoot() throws Exception {
        assertNull("null 输入", DistributionLayout.rootOf(null));
        Path dir = Files.createTempDirectory("wb-unknown-");
        try {
            Path odd = Files.createDirectories(dir.resolve("somewhere").resolve("else"));
            assertNull("既不是 bin/ 也不是 classes/ → 不认", DistributionLayout.rootOf(odd));
            assertNull("文件在非 lib 目录下也不认", DistributionLayout.rootOf(dir.resolve("x.jar")));
        } finally {
            deleteQuietly(dir);
        }
    }

    /**
     * 相对路径只在真的存在时才算找到。
     */
    @Test
    public void findReturnsOnlyExistingPaths() throws Exception {
        Path root = Files.createTempDirectory("wb-find-");
        try {
            Path bin = Files.createDirectories(root.resolve("bin"));
            Files.createDirectories(root.resolve("proto").resolve("proto_desc_set"));
            Files.createDirectories(root.resolve("proto").resolve("proto_mapping"));
            Files.createFile(root.resolve("proto").resolve("proto_mapping").resolve("proto_mapping.xml"));

            assertEquals("存在的目录要能找到", root.resolve("proto").resolve("proto_desc_set").normalize(),
                    DistributionLayout.findFrom(bin, DistributionLayout.PROTO_DESC_SET));
            assertEquals("存在的文件要能找到", root.resolve("proto").resolve("proto_mapping")
                            .resolve("proto_mapping.xml").normalize(),
                    DistributionLayout.findFrom(bin, DistributionLayout.PROTO_MAPPING));
            assertNull("不存在的路径必须返回 null，不能返回一个不存在的 Path",
                    DistributionLayout.findFrom(bin, "proto/nope"));
        } finally {
            deleteQuietly(root);
        }
    }

    /**
     * 常量本身要指向发行包里真实会放的位置 —— 拼错一个字母就会静默退化成"找不到"。
     */
    @Test
    public void relativePathsMatchTheAssemblyLayout() {
        assertEquals("proto/proto_desc_set", DistributionLayout.PROTO_DESC_SET);
        assertEquals("proto/proto_mapping/proto_mapping.xml", DistributionLayout.PROTO_MAPPING);
        assertEquals("config", DistributionLayout.CONFIG_DIR);
        assertEquals("发行包内 config/ 下的 msWorkspaceConfig.xml",
                "config/msWorkspaceConfig.xml",
                com.zyd.game.windowbench.fleet.ServerWorkspace.DISTRIBUTION_RELATIVE);
    }

    private static void deleteQuietly(Path path) {
        try (java.util.stream.Stream<Path> walk = Files.walk(path)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                    // 临时目录清理失败不影响用例结论
                }
            });
        } catch (Exception ignored) {
            // 同上
        }
    }
}
