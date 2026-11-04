package com.zyd.game.engine.api;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.BeforeClass;
import org.junit.Test;

/**
 * engine-api 的结构守卫：包有职责说明、module-info 与源码一致、<b>契约层不得依赖运行时</b>。
 *
 * <p>
 * <b>定位</b>：我让它与 engine 模块的 {@code PackageStructureTest} 互补。后者守"引擎内部的包结构"，
 * 本类守"契约层与运行时之间的边界"——这是拆模块的核心不变量，也是唯一无法靠编译器
 * 直接挡住的那条（编译器只挡"模块图里没 requires"，挡不住"源码里写了个运行时类的全限定名"
 * 这种文档性引用）。
 *
 * <p>
 * <b>我为什么需要它（三条都是真实风险）</b>：
 * <ul>
 * <li><b>契约层反向依赖运行时</b>：只要有人为了图省事在 api 里 import 一个
 * {@code com.zyd.game.engine.*} 的运行时类型，本模块就无法再被"只想写扩展"的消费方
 * 单独依赖，拆模块的收益直接归零 —— 而且这种改动<b>编译能过</b>（Maven 里两个模块互可见），
 * 只有在模块路径上跑才炸。</li>
 * <li><b>module-info 与源码不一致</b>：移包时最容易漏 {@code exports}，漏了不会编译失败，
 * 而是消费方报"包不可见"。</li>
 * <li><b>包缺职责说明</b>：本模块每个包都必须有 {@code package-info.java}。</li>
 * </ul>
 *
 * <p>
 * <b>并发约定</b>：我只读静态状态，JUnit 默认单线程跑。
 */
public class PackageStructureTest {

    /** 契约层的包前缀。我按它扫源码，所以包名改了这里必须跟着改。 */
    private static final String API_PREFIX = "com.zyd.game.engine.api";

    /** 运行时模块的模块名。我按它扫源码：它出现在 api 里，就说明契约层反向依赖了实现层。 */
    private static final String RUNTIME_MODULE = "com.zyd.game.engine";

    private static final Pattern EXPORT = Pattern.compile("(?m)^\\s*exports\\s+([\\w.]+)\\s*;");
    private static final Pattern REQUIRE = Pattern.compile("(?m)^\\s*requires\\s+(?:transitive\\s+|static\\s+)*([\\w.]+)\\s*;");
    private static final Pattern RUNTIME_IMPORT = Pattern.compile("(?m)^import\\s+(" + RUNTIME_MODULE + "\\.[\\w.]+)\\s*;");
    private static final Pattern RUNTIME_DEPENDENCY = Pattern.compile("<artifactId>engine</artifactId>");
    private static final Pattern COMMAND_SUBCLASS = Pattern.compile(
            "(?m)^\\s*(?:(public|protected|private)\\s+)?(abstract\\s+)?(?:final\\s+)?class\\s+(\\w+)\\s+extends\\s+(Command|ListCommand)\\b");

    private static File apiSourceRoot;
    private static List<File> sources;
    private static Set<String> packages;

    @BeforeClass
    public static void scanSources() throws IOException {
        apiSourceRoot = new File("src/main/java/com/zyd/game/engine/api");
        assertTrue("契约层源码目录不存在（工作目录=" + new File(".").getAbsolutePath() + "）",
                apiSourceRoot.isDirectory());
        sources = new ArrayList<File>();
        collect(apiSourceRoot, sources);
        assertFalse("契约层源码目录为空，用例已失效", sources.isEmpty());

        packages = new TreeSet<String>();
        for (File source : sources) {
            String relative = apiSourceRoot.toURI().relativize(source.toURI()).getPath();
            String dir = relative.contains("/") ? relative.substring(0, relative.lastIndexOf('/')) : "";
            packages.add(API_PREFIX + (dir.isEmpty() ? "" : "." + dir.replace('/', '.')));
        }
    }

    /**
     * 我要求每个包都有 {@code package-info.java}（本仓库约定：包要说清定位 / 依赖方向 / 边界）。
     */
    @Test
    public void everyApiPackageHasPackageInfo() {
        List<String> missing = new ArrayList<String>();
        for (String pkg : packages) {
            String path = pkg.replace('.', '/') + "/package-info.java";
            File f = new File("src/main/java/" + path);
            if (!f.isFile()) {
                missing.add(pkg);
            }
        }
        if (!missing.isEmpty()) {
            fail("以下契约层包没有 package-info.java：" + missing
                    + System.lineSeparator()
                    + "判据：包说明是「这个包该放什么」的唯一出处；漏写时它只存在于作者脑子里。");
        }
    }

    /**
     * 我要求 module-info 的 {@code exports} 与源码里的包集合一致 —— 移包时最容易漏的就是它。
     */
    @Test
    public void moduleDescriptorExportsExactlyTheSourcePackages() throws IOException {
        String text = readModuleInfo();
        Set<String> exported = new TreeSet<String>();
        Matcher matcher = EXPORT.matcher(text);
        while (matcher.find()) {
            exported.add(matcher.group(1));
        }
        Set<String> notExported = new TreeSet<String>(packages);
        notExported.removeAll(exported);
        Set<String> exportedButMissing = new TreeSet<String>(exported);
        exportedButMissing.removeAll(packages);
        if (!notExported.isEmpty() || !exportedButMissing.isEmpty()) {
            fail("module-info 的 exports 与源码里的包不一致："
                    + System.lineSeparator() + "  源码有但没导出：" + notExported
                    + System.lineSeparator() + "  导出了但源码没有：" + exportedButMissing);
        }
    }

    /**
     * 契约层不得依赖运行时模块。我先看 pom：只要本模块声明了对 {@code engine} 的依赖，
     * "契约层可被单独依赖"这条就破了（而且此后 {@code apiSourcesNeverImportTheRuntimeModule}
     * 也就挡不住 import 了，因为类变得可见）。
     * <p>
     * <b>这条用例是可证伪的</b>：往 {@code engine-api/pom.xml} 里加一条
     * {@code <artifactId>engine</artifactId>} 依赖，它立刻失败。
     * （注意：不声明依赖时，{@code import com.zyd.game.engine.*} 会直接编译失败 ——
     * 编译器是第一道防线，本用例是第二道：挡住"为了省事把运行时加进来"。）
     */
    @Test
    public void modulePomNeverDependsOnTheRuntimeModule() throws IOException {
        File pom = new File("pom.xml");
        assertTrue("找不到本模块 pom：" + pom.getAbsolutePath(), pom.isFile());
        String text = new String(Files.readAllBytes(pom.toPath()), StandardCharsets.UTF_8);
        assertFalse("engine-api 的 pom 不得声明对运行时模块 engine 的依赖（那会让契约层无法被单独依赖）",
                RUNTIME_DEPENDENCY.matcher(text).find());
    }

    /**
     * 契约层<b>不得</b>出现对运行时模块的 import（这是我拆模块的核心不变量）。
     */
    @Test
    public void apiSourcesNeverImportTheRuntimeModule() throws IOException {
        List<String> offenders = new ArrayList<String>();
        for (File source : sources) {
            String text = new String(Files.readAllBytes(source.toPath()), StandardCharsets.UTF_8);
            Matcher matcher = RUNTIME_IMPORT.matcher(text);
            while (matcher.find()) {
                String imported = matcher.group(1);
                if (!imported.startsWith(API_PREFIX + ".")) {
                    offenders.add(source.getName() + " -> " + imported);
                }
            }
        }
        assertEquals("契约层不得 import 运行时类型（需要服务器能力请用 ServerContext 接口）："
                        + offenders,
                new ArrayList<String>(), offenders);
    }

    /**
     * 我要求 module-info 不得 {@code requires} 运行时模块：这条是上一条的"机制版"。
     */
    @Test
    public void moduleDescriptorNeverRequiresTheRuntimeModule() throws IOException {
        String text = readModuleInfo();
        Set<String> required = new LinkedHashSet<String>();
        Matcher matcher = REQUIRE.matcher(text);
        while (matcher.find()) {
            required.add(matcher.group(1));
        }
        assertFalse("module-info 不得 requires 运行时模块：" + RUNTIME_MODULE + "（实际：" + required + "）",
                required.contains(RUNTIME_MODULE));
    }

    /**
     * 契约层里继承 {@code Command} 的具体类，我要求它显式声明自己的生命周期阶段。
     * <p>
     * 与 engine 的 {@code CommandStageDeclarationTest} 同源：那条守引擎侧的命令，
     * 这条守契约侧的（目前是 {@code Extension}，它把阶段声明为 {@code final}）。
     */
    @Test
    public void everyConcreteCommandInApiDeclaresItsOwnStage() throws IOException {
        List<String> missing = new ArrayList<String>();
        List<String> scanned = new ArrayList<String>();
        for (File source : sources) {
            String text = new String(Files.readAllBytes(source.toPath()), StandardCharsets.UTF_8);
            Matcher matcher = COMMAND_SUBCLASS.matcher(text);
            while (matcher.find()) {
                String typeName = matcher.group(3);
                boolean isAbstract = matcher.group(2) != null;
                scanned.add(typeName);
                if (isAbstract) {
                    continue;
                }
                if (!text.contains("LifecycleStage.")) {
                    missing.add(source.getName() + " -> " + typeName);
                }
            }
        }
        assertTrue("没有扫到任何 Command 子类，说明正则或源码路径已失效。found=" + scanned,
                scanned.size() >= 1);
        assertEquals("以下契约层命令没有声明 LifecycleStage：" + missing,
                new ArrayList<String>(), missing);
    }

    private static String readModuleInfo() throws IOException {
        File moduleInfo = new File("src/main/java/module-info.java");
        assertTrue("找不到 module-info.java：" + moduleInfo.getAbsolutePath(), moduleInfo.isFile());
        return new String(Files.readAllBytes(moduleInfo.toPath()), StandardCharsets.UTF_8);
    }

    private static void collect(File dir, List<File> out) {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (child.isDirectory()) {
                collect(child, out);
            } else if (child.getName().endsWith(".java")) {
                out.add(child);
            }
        }
    }
}