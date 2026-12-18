package com.zyd.game.gameserver;

import org.junit.Test;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * 包文档守卫：每个包要么有 {@code package-info.java}，要么在 {@link #PENDING} 里登记并写明原因。
 *
 * <h2>为什么要有这条</h2>
 * 仓库约定要求「每个包写清职责 / 依赖方向 / 边界」。但本模块是从外部的工程迁入的，
 * 有些包的职责边界当时还没核实清楚 —— 按文件名猜出来的文档比没有更糟：读者会当成事实。
 * （{@code define} 与 {@code reload} 就是这种：当时没写文档、只登记，后来分别在 2026-11-02 与
 * 2026-11-18 被整体删除。）
 * 所以这里<b>不要求「全都写了」</b>，而要求「没写的必须被显式登记」：
 * 缺口是可见的、有理由的，而不是随着时间被忘掉。
 *
 * <h2>为什么扫编译产物而不是源码树</h2>
 * {@code package-info.java} 会编译成 {@code package-info.class}，与业务类在同一个目录下 ——
 * 所以「哪些包有文档」在 {@code target/classes} 里就能直接看出来，不需要知道源码根在哪
 * （源码根依赖 {@code user.dir}，在 IDE 与 Maven 下不一致，是这类守卫最常见的假失败来源）。
 *
 * <h2>它证明什么、不证明什么</h2>
 * 证明：覆盖率缺口被登记过、登记表没有过期项（写了文档却没从 PENDING 删、或 PENDING 里有已不存在的包）。
 * <b>不证明</b>文档内容正确 —— 那只能靠评审。
 */
public class PackageInfoCoverageTest {

    /**
     * 尚未写 {@code package-info} 的包，以及<b>为什么不写</b>。
     *
     * <p>写清楚文档之后，把这一项删掉即可（守卫会检查「登记了但已经有文档」的情况并报错，
     * 所以不会出现「两边都写了、谁也没删」的漂移）。
     */
    private static final String[][] PENDING = {
            // 2026-11-02：define / expr.conditional / container 三个包已删除（S02），
            // rmi 包已补 package-info —— 登记表清空。
            // 2026-12-18：user.account 已补 package-info（账号入站操作：解析 / 实名）。
            // 同日：房间框架（module.room / module.room.runtime）仍是在建工作，
            // 设计是草案（docs/plans/todo/room-framework-design-2026-12-17.md），
            // 包级职责与 runtime 的分界随设计定稿后再补文档。
            {"com.zyd.game.gameserver.module.room",
                    "通用房间框架，2026-12-17 设计草案仍在施工；包级职责定稿后补 package-info"},
            {"com.zyd.game.gameserver.module.room.runtime",
                    "同上：房间 actor 承载 / 房间表，与 core 的分界随设计定稿后补"},
    };

    @Test
    public void everyPackageHasDocOrIsRegisteredAsPending() throws Exception {
        Path classesRoot = classesRoot();
        Set<String> packages = collectPackages(classesRoot);
        Set<String> documented = collectDocumented(classesRoot);
        Set<String> pending = new TreeSet<String>();
        for (String[] entry : PENDING) {
            pending.add(entry[0]);
        }

        assertFalse("没扫到任何包，说明扫描根不对：" + classesRoot, packages.isEmpty());

        Set<String> missing = new TreeSet<String>(packages);
        missing.removeAll(documented);
        missing.removeAll(pending);
        assertTrue("以下包既没有 package-info 也不在 PENDING 里登记（新增包时二选一）：" + missing,
                missing.isEmpty());

        // 登记表不能过期：写了文档就要从 PENDING 删掉。
        Set<String> documentedButPending = new TreeSet<String>(documented);
        documentedButPending.retainAll(pending);
        assertTrue("这些包已经有 package-info 了，请从 PENDING 里删掉：" + documentedButPending,
                documentedButPending.isEmpty());

        // 登记表不能指向不存在的包（改名/删包后忘了改这里）。
        Set<String> pendingButMissing = new TreeSet<String>(pending);
        pendingButMissing.removeAll(packages);
        assertTrue("PENDING 里登记的包不存在了（改过名或删过？）：" + pendingButMissing,
                pendingButMissing.isEmpty());

        System.out.println("[PackageInfoCoverageTest] packages=" + packages.size()
                + " documented=" + documented.size() + " pending=" + pending.size());
    }

    /** 每个 PENDING 项都必须写清原因 —— 空原因等于「没登记」。 */
    @Test
    public void pendingEntriesCarryReason() {
        for (String[] entry : PENDING) {
            assertEquals("PENDING 项必须正好两个元素：包名 + 原因", 2, entry.length);
            assertFalse("PENDING 项缺少原因：" + entry[0], entry[1].trim().isEmpty());
        }
    }

    private static Path classesRoot() throws URISyntaxException {
        Path root = Paths.get(PackageInfoCoverageTest.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI());
        if (!Files.isDirectory(root)) {
            // 不静默跳过：扫不到源码产物时，这条守卫等于没跑，必须让人知道。
            throw new IllegalStateException("守卫需要从 target/classes 目录运行，当前是：" + root);
        }
        // 用例类的 code source 是 target/test-classes，而包文档在主产物里 —— 必须换到兄弟目录，
        // 否则扫到的是「测试类所在的包」（user/zone/dev/admin/根包），会把它们误判成缺文档。
        if ("test-classes".equals(root.getFileName().toString())) {
            Path mainClasses = root.resolveSibling("classes");
            if (Files.isDirectory(mainClasses)) {
                return mainClasses;
            }
        }
        return root;
    }

    /** 有业务类的包（不含只有 package-info 的空包）。 */
    private static Set<String> collectPackages(Path classesRoot) throws IOException {
        Set<String> packages = new TreeSet<String>();
        try (Stream<Path> stream = Files.walk(classesRoot)) {
            stream.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".class"))
                    .filter(path -> !path.getFileName().toString().equals("package-info.class"))
                    .forEach(path -> {
                        String relative = classesRoot.relativize(path).toString().replace('\\', '/');
                        int lastSlash = relative.lastIndexOf('/');
                        if (lastSlash > 0) {
                            packages.add(relative.substring(0, lastSlash).replace('/', '.'));
                        } else {
                            packages.add("");  // 默认包
                        }
                    });
        }
        return packages;
    }

    private static Set<String> collectDocumented(Path classesRoot) throws IOException {
        Set<String> documented = new TreeSet<String>();
        try (Stream<Path> stream = Files.walk(classesRoot)) {
            stream.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().equals("package-info.class"))
                    .forEach(path -> {
                        String relative = classesRoot.relativize(path).toString().replace('\\', '/');
                        int lastSlash = relative.lastIndexOf('/');
                        documented.add(lastSlash > 0
                                ? relative.substring(0, lastSlash).replace('/', '.')
                                : "");
                    });
        }
        return documented;
    }
}
