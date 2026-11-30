package com.zyd.game.windowbench;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 运行 classpath 装配器：把"业务模块 + 依赖 jar"拼成一条完整 classpath。
 * <p>
 * 为什么需要它（而不是让人手抄一段 classpath）：接真实业务负载时，classpath 要包含
 * mainserver、它的全部传递依赖、以及本地 Maven 仓库里散落的 jar，条目可达数百个，
 * 手工维护必然出错且无法复现。
 * <p>
 * 装配顺序（前面的生效，故顺序有意义）：
 * <ol>
 *   <li>{@code <modulesRoot>/*}{@code /target/classes}：本项目各模块的编译产物（业务模块在这里）；</li>
 *   <li>{@link #REQUIRED_JARS_FILE 清单}里列出的 jar：被明确验证过的那一份依赖；</li>
 *   <li>Maven 仓库里其余 jar：补齐业务模块的传递依赖。</li>
 * </ol>
 * 结果会缓存到文件（{@code target/windowbench-classpath.txt}），避免每次运行都扫仓库。
 * <p>
 * 用 Java 而不是 shell 脚本实现的原因见仓库约定：shell 的编码/转义极易出错，
 * 且无法单测；这里全部走 {@code java.nio}，并显式使用 UTF-8。
 */
public final class ClasspathAssembler {

    /**
     * 明确的必需 jar 清单（相对 Maven 仓库根）。
     * <p>
     * 放在数据文件里而不是代码里：换依赖版本时改清单即可，不需要改代码、不需要重新编译。
     * 文件不存在时跳过这一步（只靠模块产物 + 仓库扫描也能跑，只是可能缺个别 jar）。
     */
    public static final String REQUIRED_JARS_FILE = "required-jars.txt";

    /**
     * 缓存文件名（放在模块的 target 目录下，随构建清理）。
     */
    public static final String CACHE_FILE_NAME = "windowbench-classpath.txt";

    /**
     * 必须排除的 jar：它们会<b>遮蔽 JDK 自带的实现</b>，把运行期搞坏。
     * <p>
     * 为什么必须排除而不是"尽量少加"：这些老 jar 通过 {@code META-INF/services} 抢注
     * JAXP/JAXB 等工厂实现，一旦在 classpath 上就会生效，而它们的接口版本落后于 JDK。
     * 实测踩到的具体故障：本地仓库里的旧 xerces 被扫进来后，
     * {@code ActorRuntimeConfig} 配置 JDK 内置解析器不支持的属性时报
     * {@code Property 'http://javax.xml.XMLConstants/property/accessExternalDTD' is not recognized}，
     * 于是整个 runtime 起不来。
     * <p>
     * 判断标准：凡是"JDK 已经内置同类实现"的第三方库，都不要进 classpath。
     * 新踩到时把关键字补到这里（匹配的是 jar 文件名，忽略大小写）。
     */
    private static final List<String> SHADOWING_JAR_KEYWORDS = List.of(
            "xerces",
            "xml-apis",
            "xmlparserapis",
            "serializer",
            "jaxb-impl",
            "jaxb-api",
            "javax.activation"
    );

    /**
     * 本地仓库里损坏的 jar：读它的 CEN header 会失败，导致 javac 直接报错退出。
     * <p>
     * 用例：{@code aspectjweaver-1.8.9.jar} 在本机 {@code G:\apache-maven-3.9.9\repository}
     * 与 {@code ~/.m2/repository} 两个仓库里都是坏的，报
     * {@code Invalid CEN header (invalid zip64 extra data field size)}。
     * 它对运行期没有作用（不做 AspectJ 织入），排除即可。
     * <p>
     * 判断标准：jar 无法被正常解压 = 从 classpath 移除。否则它会以"某个不相干的编译错误"
     * 的形式表现出来，非常难定位。
     */
    private static final List<String> CORRUPT_JAR_KEYWORDS = List.of(
            "aspectjweaver-1.8.9.jar"
    );

    private ClasspathAssembler() {
    }

    /**
     * 装配并返回 classpath；若缓存存在且未要求刷新，直接返回缓存。
     *
     * @param modulesRoot 模块根目录（即 {@code server} 目录，其下每个子目录可能有 {@code target/classes}）
     * @param mavenRepos  Maven 本地仓库根目录（可多个，按顺序探测）
     * @param requiredJarsFile 必需 jar 清单文件；null 表示没有
     * @param cacheFile   缓存文件；null 表示不缓存
     * @param refresh     是否忽略缓存强制重建
     */
    public static String assemble(
            Path modulesRoot,
            List<Path> mavenRepos,
            Path requiredJarsFile,
            Path cacheFile,
            boolean refresh
    ) throws IOException {
        if (!refresh && cacheFile != null && Files.isRegularFile(cacheFile)) {
            String cached = Files.readString(cacheFile, StandardCharsets.UTF_8).trim();
            if (!cached.isEmpty()) {
                return cached;
            }
        }

        Set<String> entries = new LinkedHashSet<>();
        appendModuleClasses(modulesRoot, entries);
        appendRequiredJars(requiredJarsFile, mavenRepos, entries);
        List<String> excluded = new ArrayList<>();
        appendRepositoryJars(mavenRepos, entries, excluded);

        String classpath = String.join(java.io.File.pathSeparator, entries);
        if (!excluded.isEmpty()) {
            // 走 Report 而不是日志：本类被 ClasspathLauncher 调用，而启动器跑在"classpath 还没装配好"
            // 的时刻 —— 这里用 log4j 会让启动器直接 NoClassDefFoundError（见 ClasspathLauncher 类注释）。
            Report.line("已排除 " + excluded.size() + " 个会遮蔽 JDK 实现的 jar："
                    + String.join(", ", excluded));
        }
        if (cacheFile != null) {
            Path parent = cacheFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(cacheFile, classpath, StandardCharsets.UTF_8);
        }
        return classpath;
    }

    /**
     * 收集各模块的 {@code target/classes}。
     * <p>
     * 跳过没有 {@code target/classes} 的子目录：本项目里有些目录并不是 Maven 模块
     * （例如 {@code save}、{@code build}），也会被目录遍历扫到。
     */
    private static void appendModuleClasses(Path modulesRoot, Set<String> entries) {
        if (modulesRoot == null || !Files.isDirectory(modulesRoot)) {
            return;
        }
        try (Stream<Path> stream = Files.list(modulesRoot)) {
            List<Path> classesDirs = stream
                    .filter(Files::isDirectory)
                    .map(dir -> dir.resolve("target").resolve("classes"))
                    .filter(Files::isDirectory)
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
            for (Path dir : classesDirs) {
                entries.add(dir.toAbsolutePath().toString());
            }
        } catch (IOException ignored) {
            // 单个目录读取失败不该阻断整体装配。
        }
    }

    /**
     * 按清单追加 jar：清单里每行一个相对路径（相对 Maven 仓库根），支持 {@code #} 注释与空行。
     */
    private static void appendRequiredJars(Path requiredJarsFile, List<Path> mavenRepos, Set<String> entries) {
        if (requiredJarsFile == null || !Files.isRegularFile(requiredJarsFile)) {
            return;
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(requiredJarsFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return;
        }
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            for (Path repo : mavenRepos) {
                Path jar = repo.resolve(line.replace('/', java.io.File.separatorChar));
                if (Files.isRegularFile(jar)) {
                    entries.add(jar.toAbsolutePath().toString());
                    break;
                }
            }
        }
    }

    /**
     * 追加仓库里的其余 jar，补齐业务模块的传递依赖。
     * <p>
     * 排除 {@code -sources.jar}/{@code -javadoc.jar}：它们对运行没有任何作用，只会拉长 classpath。
     */
    private static void appendRepositoryJars(List<Path> mavenRepos, Set<String> entries, List<String> excluded) {
        for (Path repo : mavenRepos) {
            if (repo == null || !Files.isDirectory(repo)) {
                continue;
            }
            try (Stream<Path> stream = Files.walk(repo)) {
                List<Path> jars = stream
                        .filter(Files::isRegularFile)
                        .filter(path -> path.getFileName().toString().endsWith(".jar"))
                        .filter(path -> !isExcludedBySuffix(path.getFileName().toString()))
                        .map(path -> path.toAbsolutePath())
                        .sorted()
                        .toList();
                for (Path jar : jars) {
                    String name = jar.getFileName().toString();
                    if (isShadowingJdk(name) || isKnownCorrupt(name)) {
                        excluded.add(name);
                        continue;
                    }
                    entries.add(jar.toString());
                }
            } catch (IOException ignored) {
                // 仓库扫描失败只影响"补齐"这一步；明确清单里的 jar 仍然可用。
            }
        }
    }

    /**
     * 源码/文档/源码包等对运行无意义的 jar（保留它们只会拉长 classpath）。
     */
    private static boolean isExcludedBySuffix(String fileName) {
        return fileName.endsWith("-sources.jar") || fileName.endsWith("-javadoc.jar");
    }

    /**
     * 是否属于"遮蔽 JDK 内置实现"的 jar（见 {@link #SHADOWING_JAR_KEYWORDS}）。
     */
    static boolean isShadowingJdk(String fileName) {
        return matches(fileName, SHADOWING_JAR_KEYWORDS);
    }

    /**
     * 是否是本地仓库里已知损坏的 jar（见 {@link #CORRUPT_JAR_KEYWORDS}）。
     */
    static boolean isKnownCorrupt(String fileName) {
        return matches(fileName, CORRUPT_JAR_KEYWORDS);
    }

    private static boolean matches(String fileName, List<String> keywords) {
        String lower = fileName.toLowerCase(java.util.Locale.ROOT);
        for (String keyword : keywords) {
            if (lower.contains(keyword.toLowerCase(java.util.Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 猜测 Maven 仓库位置：环境变量 {@code MAVEN_REPO} 优先，其次是 {@code ~/.m2/repository}。
     * <p>
     * 不硬编码机器路径：换机器/换账号时目录不同，硬编码会直接报"找不到 jar"且难以定位。
     * 需要额外仓库时用命令行参数追加。
     */
    public static List<Path> defaultMavenRepos() {
        List<Path> repos = new ArrayList<>();
        String fromEnv = System.getenv("MAVEN_REPO");
        if (fromEnv != null && !fromEnv.isBlank()) {
            repos.add(Path.of(fromEnv.trim()));
        }
        String home = System.getProperty("user.home");
        if (home != null && !home.isBlank()) {
            repos.add(Path.of(home, ".m2", "repository"));
        }
        return repos;
    }

    /**
     * 猜测模块根目录（即 {@code server} 目录）：从起始目录向上找带 {@code pom.xml} 的 {@code server}。
     * <p>
     * 找不到就返回起始目录 —— 让调用方用显式参数覆盖，而不是在这里猜一个错误的位置继续跑。
     */
    public static Path discoverModulesRoot(Path start) {
        Path current = start != null ? start.toAbsolutePath() : Path.of("").toAbsolutePath();
        while (current != null) {
            if (Files.isRegularFile(current.resolve("pom.xml")) && "server".equals(fileName(current))) {
                return current;
            }
            Path serverChild = current.resolve("server");
            if (Files.isRegularFile(serverChild.resolve("pom.xml"))) {
                return serverChild;
            }
            current = current.getParent();
        }
        return start != null ? start.toAbsolutePath() : Path.of("").toAbsolutePath();
    }

    private static String fileName(Path path) {
        Path name = path.getFileName();
        return name == null ? "" : name.toString();
    }
}
