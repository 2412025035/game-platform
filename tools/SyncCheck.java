import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 核对「源工程 → 本工程」的覆盖式同步是否完整。
 *
 * <p><b>为什么需要它</b>：覆盖式同步只做「复制 + 替换同名文件」，不会删除源端已经删掉的
 * 文件，于是会留下孤儿文件（旧类、旧资源、旧测试）；反过来，拷贝中断又会漏掉文件。
 * 编译和单测都发现不了这两类问题（孤儿类没人引用照样能编过），只有文件清单比对能。
 *
 * <p><b>输出三类差异</b>：
 * <ul>
 *   <li><b>仅目标存在</b> —— 源里没有、目标里还在：孤儿，通常应删除</li>
 *   <li><b>仅源存在</b> —— 源里有、目标里没有：漏拷</li>
 *   <li><b>内容不同</b> —— 两边都有但内容不一样：覆盖没成功，或目标端有本地改动</li>
 * </ul>
 *
 * <p><b>两组目录一起核对</b>（2026-11-18 起）：
 * <ol>
 *   <li><b>工程树</b> —— {@code --source} 与 {@code --target} 指向的两个工程根目录。
 *       {@code results/} 与 {@code windowbench/results/} 属于<b>本地归档</b>，已从工程树
 *       拆出（见下一项），所以默认排除，既不算孤儿也不会被同步删掉。</li>
 *   <li><b>results 归档</b> —— 与工程树<b>平级</b>的 {@code platform-results} 目录。
 *       它不再放在工程根下，因此单独作为一组比对：默认源
 *       {@code <源工程父目录>/platform-results}、目标 {@code <目标工程父目录>/platform-results}。
 *       两边都不存在时跳过；用 {@code --no-results} 可显式关掉。</li>
 * </ol>
 *
 * <p>比较前把 CRLF 归一化为 LF（避免行尾差异造成假阳性），二进制文件按原始字节比较。
 *
 * <p><b>运行</b>（单文件源码启动，无需编译、不参与 Maven 构建；需 JDK 18+）：
 * <pre>
 *   java tools/SyncCheck.java
 *   java tools/SyncCheck.java --source=D:\other\game-platform --fail-on-diff
 *   java tools/SyncCheck.java --results-target=G:\game-platform-results
 *   java tools/SyncCheck.java --no-results
 * </pre>
 *
 * <p>退出码：{@code 0} 一致（或存在差异但未加 {@code --fail-on-diff}）；
 * {@code 1} 存在差异且加了 {@code --fail-on-diff}；{@code 2} 参数或 IO 错误。
 *
 * <p>默认目标目录是<b>当前工作目录</b>，所以请在 {@code G:\game-platform} 下运行；
 * 也可用 {@code --target} 显式指定。
 */
public final class SyncCheck {

    private static final String DEFAULT_SOURCE = "G:\\c5001D_JDK21\\game-platform";

    /**
     * 默认源的回退候选：源工程改名过渡期（例如 {@code game-platform} 与旧名 {@code platform} 并存）时，
     * 按顺序取第一个存在的目录，省得每次手改路径。
     */
    private static final List<String> DEFAULT_SOURCE_FALLBACKS =
            List.of("G:\\c5001D_JDK21\\platform");

    /** 从工程树拆出的归档目录名：与工程根平级，不再参与工程树的比对。 */
    private static final String RESULTS_ARCHIVE_SUFFIX = "-results";

    /** 历史归档名：工程改名后归档目录可能仍叫这个，需要继续认。 */
    private static final String LEGACY_RESULTS_ARCHIVE_NAME = "platform-results";

    /** 工程树里属于本地归档的目录名，默认排除（既不算孤儿，也不会被同步删掉）。 */
    private static final List<String> DEFAULT_EXCLUDE_DIRS =
            List.of(".git", "target", ".idea", "out", "loads", "accounts", "results");

    private static final List<String> DEFAULT_EXCLUDE_FILES = List.of("*.iml");

    /**
     * 本地文件：只应存在于目标，且<b>内容也不比对</b>（含本程序自身）。
     * 源端若也有同名文件（例如它自己的 {@code .gitignore}），仍然按本地文件处理。
     */
    private static final List<String> DEFAULT_IGNORE_ONLY_IN_TARGET =
            List.of(".gitignore", "tools/SyncCheck.java", "tools/sync-check.ps1",
                    "tools/sync-github.ps1", "tools/sync-github.cmd");

    private static final int BINARY_PROBE_BYTES = 8192;

    private static final Set<String> KNOWN_OPTIONS = Set.of(
            "--source", "--target", "--exclude-dir", "--exclude-file", "--fail-on-diff",
            "--results", "--no-results", "--results-source", "--results-target");

    private SyncCheck() {
    }

    public static void main(String[] args) {
        PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
        if (Arrays.asList(args).contains("--help") || Arrays.asList(args).contains("-h")) {
            out.println(usage());
            System.exit(0);
        }
        try {
            System.exit(run(args, out));
        } catch (IllegalArgumentException e) {
            out.println("参数错误：" + e.getMessage());
            out.println();
            out.println(usage());
            System.exit(2);
        } catch (IOException e) {
            out.println("IO 错误：" + e.getMessage());
            System.exit(2);
        }
    }

    private static int run(String[] args, PrintStream out) throws IOException {
        Config config = Config.from(tokenize(args));
        Path source = config.source != null
                ? resolveDirectory(config.source, "源")
                : firstExistingSource();
        Path target = resolveDirectory(config.target, "目标");

        Comparison project = compare(source, target, config);
        out.println("[工程树]");
        out.println("  源  ：" + source + " (" + project.sourceFiles.size() + " 个文件)");
        out.println("  目标：" + target + " (" + project.targetFiles.size() + " 个文件)");
        out.println();
        printSection(out, "[仅目标存在·孤儿，通常应删除]", project.onlyTarget);
        printSection(out, "[仅源存在·漏拷]", project.onlySource);
        printSection(out, "[内容不同·覆盖失败或有本地改动]", project.changed);
        printSection(out, "[已忽略·本地文件]", project.ignored);

        int diffCount = project.diffCount();
        int staleResults = 0;

        if (config.resultsEnabled) {
            Path resultsSource = config.resultsSource != null
                    ? resolveOptionalDirectory(config.resultsSource)
                    : optionalResultsArchive(source);
            Path resultsTarget = config.resultsTarget != null
                    ? resolveOptionalDirectory(config.resultsTarget)
                    : optionalResultsArchive(target);

            out.println();
            out.println("[results 归档]");
            if (resultsSource == null && resultsTarget == null) {
                out.println("  两侧都没有 " + describeResultsArchives(source, target) + "，跳过");
            } else if (resultsSource == null || resultsTarget == null) {
                out.println("  源  ：" + (resultsSource == null ? "（不存在）" : resultsSource.toString()));
                out.println("  目标：" + (resultsTarget == null ? "（不存在）" : resultsTarget.toString()));
                String missingSide = resultsSource == null ? "源" : "目标";
                Path expected = resultsSource == null
                        ? expectedResultsArchive(source)
                        : expectedResultsArchive(target);
                out.println("  ⚠ " + missingSide + "侧缺少 "
                        + describeResultsArchives(source, target)
                        + (expected == null ? "" : "（期望 " + expected + "）") + "，归档没有同步");
                diffCount++;
            } else {
                Comparison results = compare(resultsSource, resultsTarget, config);
                out.println("  源  ：" + resultsSource + " (" + results.sourceFiles.size() + " 个文件)");
                out.println("  目标：" + resultsTarget + " (" + results.targetFiles.size() + " 个文件)");
                out.println();
                printSection(out, "[仅目标存在·孤儿，通常应删除]", results.onlyTarget);
                printSection(out, "[仅源存在·漏拷]", results.onlySource);
                printSection(out, "[内容不同·覆盖失败或有本地改动]", results.changed);
                printSection(out, "[已忽略·本地文件]", results.ignored);
                diffCount += results.diffCount();
            }

            staleResults = countInTreeResults(target);
            if (staleResults > 0) {
                out.println();
                out.println("  ⚠ 工程树里仍有 results/（" + staleResults + " 个文件）：归档已拆到平级的 "
                        + describeResultsArchives(source, target) + "，这个目录应移出工程根");
            }
        }

        out.println();
        if (diffCount == 0) {
            out.println("结果：一致");
            return 0;
        }
        out.println("结果：不一致（" + diffCount + " 处）");
        return config.failOnDiff ? 1 : 0;
    }

    /** 比对一个目录对，产出四类清单；调用方决定怎么打印、怎么计入总数。 */
    private static Comparison compare(Path source, Path target, Config config) throws IOException {
        Comparison result = new Comparison(source, target);
        result.sourceFiles = listRelativeFiles(source, config);
        result.targetFiles = listRelativeFiles(target, config);

        Set<String> sourceSet = new LinkedHashSet<>(result.sourceFiles);
        Set<String> targetSet = new LinkedHashSet<>(result.targetFiles);

        for (String file : result.targetFiles) {
            if (sourceSet.contains(file)) {
                continue;
            }
            if (config.ignoreOnlyInTarget.contains(file)) {
                result.ignored.add(file);
            } else {
                result.onlyTarget.add(file);
            }
        }

        for (String file : result.sourceFiles) {
            if (!targetSet.contains(file)) {
                result.onlySource.add(file);
            }
        }

        for (String file : result.sourceFiles) {
            if (!targetSet.contains(file) || config.ignoreOnlyInTarget.contains(file)) {
                continue;
            }
            if (!hash(source.resolve(file)).equals(hash(target.resolve(file)))) {
                result.changed.add(file);
            }
        }
        return result;
    }

    /** 工程树里残留的 {@code results/} 文件数：它已被拆出，留着只说明还没搬走。 */
    private static int countInTreeResults(Path target) throws IOException {
        Path inTree = target.resolve("results");
        if (!Files.isDirectory(inTree)) {
            return 0;
        }
        try (Stream<Path> stream = Files.walk(inTree)) {
            return (int) stream.filter(Files::isRegularFile).count();
        }
    }

    /** 支持 {@code --key=value} 与 {@code --key value} 两种写法，重复的键收成多值。 */
    private static Map<String, List<String>> tokenize(String[] args) {
        Map<String, List<String>> options = new LinkedHashMap<>();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (!arg.startsWith("-")) {
                throw new IllegalArgumentException("无法识别的参数：" + arg);
            }
            int eq = arg.indexOf('=');
            String key;
            String value;
            if (eq > 0) {
                key = arg.substring(0, eq);
                value = arg.substring(eq + 1).trim();
            } else {
                key = arg;
                value = null;
            }
            if (!KNOWN_OPTIONS.contains(key) && !isFlag(key)) {
                throw new IllegalArgumentException("无法识别的参数：" + key);
            }
            if (value == null) {
                if (isFlag(key)) {
                    value = "";
                } else if (i + 1 < args.length) {
                    value = args[++i].trim();
                } else {
                    throw new IllegalArgumentException(key + " 后面需要跟值");
                }
            }
            if (value.isEmpty() && !isFlag(key)) {
                throw new IllegalArgumentException(key + " 后面需要跟值");
            }
            options.computeIfAbsent(key, k -> new ArrayList<>()).add(value);
        }
        return options;
    }

    private static boolean isFlag(String key) {
        return "--fail-on-diff".equals(key) || "--help".equals(key) || "-h".equals(key)
                || "--results".equals(key) || "--no-results".equals(key);
    }

    private static Path resolveDirectory(String path, String role) throws IOException {
        Path dir = Paths.get(path).toAbsolutePath().normalize();
        if (!Files.isDirectory(dir)) {
            throw new IOException(role + "目录不存在：" + dir);
        }
        return dir;
    }

    /** 归档目录允许不存在（首次还没建），返回 null 表示这一侧没有。 */
    private static Path resolveOptionalDirectory(String path) {
        Path dir = Paths.get(path).toAbsolutePath().normalize();
        return Files.isDirectory(dir) ? dir : null;
    }

    /** 未显式给 {@code --source} 时，按候选顺序取第一个存在的默认源。 */
    private static Path firstExistingSource() throws IOException {
        for (String candidate : defaultSourceCandidates()) {
            Path dir = Paths.get(candidate).toAbsolutePath().normalize();
            if (Files.isDirectory(dir)) {
                return dir;
            }
        }
        throw new IOException("默认源目录都不存在：" + defaultSourceCandidates()
                + "；请用 --source=<路径> 指定");
    }

    private static List<String> defaultSourceCandidates() {
        List<String> candidates = new ArrayList<>();
        candidates.add(DEFAULT_SOURCE);
        candidates.addAll(DEFAULT_SOURCE_FALLBACKS);
        return candidates;
    }

    /**
     * results 归档的候选名：优先「工程根目录名 + {@code -results}」，再回退历史名。
     * <p>工程改名（{@code platform} → {@code game-platform}）后归档目录未必跟着改名，
     * 两种名字都认才不会误报「归档没有同步」。
     */
    private static List<String> resultsArchiveNames(Path projectRoot) {
        Path fileName = projectRoot == null ? null : projectRoot.getFileName();
        if (fileName == null) {
            return List.of(LEGACY_RESULTS_ARCHIVE_NAME);
        }
        String derived = fileName.toString() + RESULTS_ARCHIVE_SUFFIX;
        if (derived.equals(LEGACY_RESULTS_ARCHIVE_NAME)) {
            return List.of(derived);
        }
        return List.of(derived, LEGACY_RESULTS_ARCHIVE_NAME);
    }

    /** 按候选名探测归档目录，返回第一个存在的；都没有时返回 null。 */
    private static Path optionalResultsArchive(Path projectRoot) {
        Path parent = projectRoot == null ? null : projectRoot.getParent();
        if (parent == null) {
            return null;
        }
        for (String name : resultsArchiveNames(projectRoot)) {
            Path child = parent.resolve(name);
            if (Files.isDirectory(child)) {
                return child;
            }
        }
        return null;
    }

    /** 期望的归档路径（取首选候选名），只用于提示，不要求存在。 */
    private static Path expectedResultsArchive(Path projectRoot) {
        Path parent = projectRoot == null ? null : projectRoot.getParent();
        if (parent == null) {
            return null;
        }
        return parent.resolve(resultsArchiveNames(projectRoot).get(0));
    }

    /** 提示文本里展示的归档候选名（两者一致时只显示一个）。 */
    private static String describeResultsArchives(Path source, Path target) {
        List<String> sourceNames = resultsArchiveNames(source);
        List<String> targetNames = resultsArchiveNames(target);
        if (sourceNames.equals(targetNames)) {
            return sourceNames.size() == 1
                    ? sourceNames.get(0)
                    : sourceNames.get(0) + "（或 " + sourceNames.get(1) + "）";
        }
        return "源侧 " + sourceNames + " / 目标侧 " + targetNames;
    }

    private static List<String> listRelativeFiles(Path root, Config config) throws IOException {
        try (Stream<Path> stream = Files.walk(root)) {
            return stream
                    .filter(Files::isRegularFile)
                    .map(file -> root.relativize(file).toString().replace('\\', '/'))
                    .filter(rel -> !isInExcludedDir(rel, config.excludeDirs))
                    .filter(rel -> !isExcludedFile(rel, config.excludeFileMatchers))
                    .collect(Collectors.toList());
        }
    }

    private static boolean isInExcludedDir(String relativePath, Set<String> excludeDirs) {
        if (excludeDirs.isEmpty()) {
            return false;
        }
        String[] parts = relativePath.split("/");
        for (int i = 0; i < parts.length - 1; i++) {
            if (excludeDirs.contains(parts[i])) {
                return true;
            }
        }
        return false;
    }

    private static boolean isExcludedFile(String relativePath, List<PathMatcher> matchers) {
        Path name = Paths.get(relativePath).getFileName();
        for (PathMatcher matcher : matchers) {
            if (matcher.matches(name)) {
                return true;
            }
        }
        return false;
    }

    private static String hash(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        int probe = Math.min(bytes.length, BINARY_PROBE_BYTES);
        boolean binary = false;
        for (int i = 0; i < probe; i++) {
            if (bytes[i] == 0) {
                binary = true;
                break;
            }
        }
        if (!binary) {
            String text = new String(bytes, StandardCharsets.UTF_8).replace("\r\n", "\n");
            bytes = text.getBytes(StandardCharsets.UTF_8);
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format("%02X", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256", e);
        }
    }

    private static void printSection(PrintStream out, String title, Set<String> items) {
        if (items.isEmpty()) {
            out.println("  " + title + " 0");
            return;
        }
        out.println("  " + title + " " + items.size());
        for (String item : items) {
            out.println("      " + item);
        }
    }

    private static String usage() {
        return String.join(System.lineSeparator(),
                "用法：java tools/SyncCheck.java [选项]",
                "  --source=<路径>          源工程根目录，默认 " + DEFAULT_SOURCE,
                "  --target=<路径>          目标工程根目录，默认当前工作目录",
                "  --exclude-dir=<名字>     追加排除的目录名（默认已排除 results/target/.git/.idea 等），可重复",
                "  --exclude-file=<通配>    追加排除的文件名通配（默认 *.iml），可重复",
                "  --results                核对平级的 results 归档（默认自动：任一侧存在就核对）",
                "  --no-results             不核对 results 归档",
                "  --results-source=<路径>  results 归档的源，默认 <源工程父目录>/<工程名>-results（兼容 "
                        + LEGACY_RESULTS_ARCHIVE_NAME + "）",
                "  --results-target=<路径>  results 归档的目标，默认 <目标工程父目录>/<工程名>-results（兼容 "
                        + LEGACY_RESULTS_ARCHIVE_NAME + "）",
                "  --fail-on-diff           存在差异时以退出码 1 结束（可作提交前钩子）",
                "  --help                   打印本帮助",
                "注：--key value 与 --key=value 两种写法都支持。");
    }

    /** 一次比对的结果：源/目标文件清单，以及四类差异。 */
    private static final class Comparison {

        private final Path source;
        private final Path target;
        private List<String> sourceFiles = List.of();
        private List<String> targetFiles = List.of();
        private final Set<String> onlyTarget = new TreeSet<>();
        private final Set<String> ignored = new TreeSet<>();
        private final Set<String> onlySource = new TreeSet<>();
        private final Set<String> changed = new TreeSet<>();

        private Comparison(Path source, Path target) {
            this.source = source;
            this.target = target;
        }

        private int diffCount() {
            return onlyTarget.size() + onlySource.size() + changed.size();
        }
    }

    private static final class Config {

        private String source;
        private String target = System.getProperty("user.dir");
        private final Set<String> excludeDirs = new LinkedHashSet<>(DEFAULT_EXCLUDE_DIRS);
        private final List<PathMatcher> excludeFileMatchers = new ArrayList<>();
        private final Set<String> ignoreOnlyInTarget = new LinkedHashSet<>(DEFAULT_IGNORE_ONLY_IN_TARGET);
        private boolean failOnDiff;
        private boolean resultsEnabled = true;
        private String resultsSource;
        private String resultsTarget;

        private Config() {
            for (String pattern : DEFAULT_EXCLUDE_FILES) {
                excludeFileMatchers.add(glob(pattern));
            }
        }

        private static Config from(Map<String, List<String>> options) {
            Config config = new Config();
            if (options.containsKey("--source")) {
                config.source = last(options, "--source");
            }
            if (options.containsKey("--target")) {
                config.target = last(options, "--target");
            }
            if (options.containsKey("--exclude-dir")) {
                config.excludeDirs.addAll(options.get("--exclude-dir"));
            }
            if (options.containsKey("--exclude-file")) {
                for (String pattern : options.get("--exclude-file")) {
                    config.excludeFileMatchers.add(glob(pattern));
                }
            }
            if (options.containsKey("--results")) {
                config.resultsEnabled = true;
            }
            if (options.containsKey("--no-results")) {
                config.resultsEnabled = false;
            }
            if (options.containsKey("--results-source")) {
                config.resultsSource = last(options, "--results-source");
            }
            if (options.containsKey("--results-target")) {
                config.resultsTarget = last(options, "--results-target");
            }
            config.failOnDiff = options.containsKey("--fail-on-diff");
            return config;
        }

        private static String last(Map<String, List<String>> options, String key) {
            List<String> values = options.get(key);
            return values.get(values.size() - 1);
        }

        private static PathMatcher glob(String pattern) {
            return FileSystems.getDefault().getPathMatcher("glob:" + pattern);
        }
    }
}