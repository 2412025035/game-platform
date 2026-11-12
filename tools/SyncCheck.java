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
 * <p>比较前把 CRLF 归一化为 LF（避免行尾差异造成假阳性），二进制文件按原始字节比较。
 *
 * <p><b>运行</b>（单文件源码启动，无需编译、不参与 Maven 构建；需 JDK 18+）：
 * <pre>
 *   java tools/SyncCheck.java
 *   java tools/SyncCheck.java --source=D:\other\platform --fail-on-diff
 *   java tools/SyncCheck.java --target G:\platform --exclude-dir docs
 * </pre>
 *
 * <p>退出码：{@code 0} 一致（或存在差异但未加 {@code --fail-on-diff}）；
 * {@code 1} 存在差异且加了 {@code --fail-on-diff}；{@code 2} 参数或 IO 错误。
 *
 * <p>默认目标目录是<b>当前工作目录</b>，所以请在 {@code G:\platform} 下运行；
 * 也可用 {@code --target} 显式指定。
 */
public final class SyncCheck {

    private static final String DEFAULT_SOURCE = "G:\\c5001D_JDK21\\platform";

    private static final List<String> DEFAULT_EXCLUDE_DIRS =
            List.of(".git", "target", ".idea", "out", "loads", "accounts", "results");

    private static final List<String> DEFAULT_EXCLUDE_FILES = List.of("*.iml");

    /** 只应存在于目标的本地文件：单独列出，但不计入差异（含本程序自身）。 */
    private static final List<String> DEFAULT_IGNORE_ONLY_IN_TARGET =
            List.of(".gitignore", "tools/SyncCheck.java", "tools/sync-check.ps1");

    private static final int BINARY_PROBE_BYTES = 8192;

    private static final Set<String> KNOWN_OPTIONS =
            Set.of("--source", "--target", "--exclude-dir", "--exclude-file", "--fail-on-diff");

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
        Path source = resolveDirectory(config.source, "源");
        Path target = resolveDirectory(config.target, "目标");

        List<String> sourceFiles = listRelativeFiles(source, config);
        List<String> targetFiles = listRelativeFiles(target, config);

        Set<String> sourceSet = new LinkedHashSet<>(sourceFiles);
        Set<String> targetSet = new LinkedHashSet<>(targetFiles);

        Set<String> onlyTarget = new TreeSet<>();
        Set<String> ignored = new TreeSet<>();
        for (String file : targetFiles) {
            if (sourceSet.contains(file)) {
                continue;
            }
            if (config.ignoreOnlyInTarget.contains(file)) {
                ignored.add(file);
            } else {
                onlyTarget.add(file);
            }
        }

        Set<String> onlySource = new TreeSet<>();
        for (String file : sourceFiles) {
            if (!targetSet.contains(file)) {
                onlySource.add(file);
            }
        }

        Set<String> changed = new TreeSet<>();
        for (String file : sourceFiles) {
            if (!targetSet.contains(file)) {
                continue;
            }
            if (!hash(source.resolve(file)).equals(hash(target.resolve(file)))) {
                changed.add(file);
            }
        }

        out.println("源  ：" + source + " (" + sourceFiles.size() + " 个文件)");
        out.println("目标：" + target + " (" + targetFiles.size() + " 个文件)");
        out.println();
        printSection(out, "[仅目标存在·孤儿，通常应删除]", onlyTarget);
        printSection(out, "[仅源存在·漏拷]", onlySource);
        printSection(out, "[内容不同·覆盖失败或有本地改动]", changed);
        printSection(out, "[已忽略·本地文件]", ignored);

        int diffCount = onlyTarget.size() + onlySource.size() + changed.size();
        out.println();
        if (diffCount == 0) {
            out.println("结果：一致");
            return 0;
        }
        out.println("结果：不一致（" + diffCount + " 处）");
        return config.failOnDiff ? 1 : 0;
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
        return "--fail-on-diff".equals(key) || "--help".equals(key) || "-h".equals(key);
    }

    private static Path resolveDirectory(String path, String role) throws IOException {
        Path dir = Paths.get(path).toAbsolutePath().normalize();
        if (!Files.isDirectory(dir)) {
            throw new IOException(role + "目录不存在：" + dir);
        }
        return dir;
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
            out.println(title + " 0");
            return;
        }
        out.println(title + " " + items.size());
        for (String item : items) {
            out.println("    " + item);
        }
    }

    private static String usage() {
        return String.join(System.lineSeparator(),
                "用法：java tools/SyncCheck.java [选项]",
                "  --source=<路径>       源工程根目录，默认 " + DEFAULT_SOURCE,
                "  --target=<路径>       目标工程根目录，默认当前工作目录",
                "  --exclude-dir=<名字>  追加排除的目录名，可重复",
                "  --exclude-file=<通配> 追加排除的文件名通配，可重复",
                "  --fail-on-diff        存在差异时以退出码 1 结束（可作提交前钩子）",
                "  --help                打印本帮助",
                "注：--key value 与 --key=value 两种写法都支持。");
    }

    private static final class Config {

        private String source = DEFAULT_SOURCE;
        private String target = System.getProperty("user.dir");
        private final Set<String> excludeDirs = new LinkedHashSet<>(DEFAULT_EXCLUDE_DIRS);
        private final List<PathMatcher> excludeFileMatchers = new ArrayList<>();
        private final Set<String> ignoreOnlyInTarget = new LinkedHashSet<>(DEFAULT_IGNORE_ONLY_IN_TARGET);
        private boolean failOnDiff;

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
