package com.zyd.game.config.export;

import com.zyd.game.config.runtime.ConfigManifest;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * <b>调用 Luban 导出内容表，并生成产物清单</b>。
 *
 * <h2>它做什么</h2>
 * <ol>
 *   <li>执行 Luban CLI（{@code -t server -c java-json -d json}），产物写进临时目录；</li>
 *   <li>按产物文件名反推表的逻辑名，为每个 {@code *.json} 计算 sha256 与字节数；</li>
 *   <li>写出 {@code manifest.jsonl}（按表名排序，内容确定），成功后整体替换目标目录。</li>
 * </ol>
 *
 * <h2>为什么清单由这个工具生成，而不是 Luban 的模板</h2>
 * Luban 的职责是「Excel 到数据」；「这一批文件是不是同一次导出、有没有被改过」是发布纪律，
 * 属于本工程的约定。把清单放在导出工具里，保证「凡是这个工具产出的目录，都带清单」；
 * 反过来，服务端只要没看到清单就拒绝装载。
 *
 * <h2>为什么先导出到临时目录，再整体换到目标目录</h2>
 * 直接写目标目录时，若 Luban 中途失败，目录里会留下「一半新一半旧」的文件，而清单又是新的
 * —— 这会制造出一份能通过哈希校验、但内容自相矛盾的产物。所以先导到 {@code <out>.tmp}，
 * 成功后才替换。
 *
 * <h2>怎么定位 Luban</h2>
 * 按顺序：{@code --luban=} 参数 → 环境变量 {@code LUBAN_EXE} → {@code LUBAN_HOME/Luban/Luban.exe}
 * → 仓内本地配置文件 {@code tools/config-export/luban.properties}（{@code luban.exe} / {@code luban.home}，
 * 可用 {@code -Dluban.config=<路径>} 覆盖配置文件位置）。
 * 刻意不写死磁盘路径：换台机器只改本地配置或环境变量，不把「本机装了 Luban」当成工程事实。
 *
 * <p><b>并发</b>：一次进程一个调用；同一输出目录由调用方串行化。
 */
public final class LubanExportMain {

    /** 退出码：成功。 */
    public static final int EXIT_OK = 0;
    /** 退出码：Luban 校验/导出失败，或产物为空。 */
    public static final int EXIT_FAILED = 1;
    /** 退出码：参数或环境问题（找不到 Luban、目录不存在）。 */
    public static final int EXIT_USAGE = 2;

    /** 产物文件名到表逻辑名的映射：{@code item_tbcurrency.json} → {@code currency}。 */
    private static final Pattern DATA_FILE = Pattern.compile("^[a-z0-9]+_tb([a-z0-9_]+)\\.json$");

    private LubanExportMain() {
    }

    public static void main(String[] args) {
        int code;
        try {
            code = run(args);
        } catch (IllegalArgumentException e) {
            System.err.println("[LubanExport] 参数错误：" + e.getMessage());
            code = EXIT_USAGE;
        } catch (RuntimeException e) {
            System.err.println("[LubanExport] 失败：" + e.getMessage());
            code = EXIT_FAILED;
        }
        System.exit(code);
    }

    /**
     * 执行一次导出（供 CLI 与 config-studio 共用）。
     *
     * @param args 命令行参数
     * @return 退出码
     */
    static int run(String[] args) {
        Args parsed = Args.parse(args);
        Path luban = resolveLuban(parsed.luban);
        Path out = parsed.out.toAbsolutePath().normalize();
        Outcome outcome = export(luban, parsed.conf.toAbsolutePath().normalize(), parsed.target,
                out, parsed.codeDir);
        System.out.print(outcome.output());
        if (outcome.exitCode() != EXIT_OK) {
            System.err.println("[LubanExport] Luban 退出码 " + outcome.exitCode()
                    + "，产物未更新（旧产物保持不变）");
            return outcome.exitCode();
        }
        System.out.println("[LubanExport] 完成：写出 " + outcome.entries().size() + " 张表到 " + out
                + "，快照 " + ConfigManifest.snapshotId(out).substring(0, 12));
        return EXIT_OK;
    }

    /**
     * 一次导出的结果。
     *
     * @param exitCode 退出码（{@link #EXIT_OK} / {@link #EXIT_FAILED}）
     * @param output   Luban 的完整输出（给人看，也用于生成校验报告）
     * @param entries  产物清单（失败时为空）
     */
    record Outcome(int exitCode, String output, List<ConfigManifest.Entry> entries) {
    }

    /**
     * 执行导出（不打印、不退出）。
     *
     * @param luban   Luban 可执行文件
     * @param conf    luban.conf
     * @param target  分组目标（{@code server}）
     * @param out     产物目录（成功后整体替换）
     * @param codeDir 生成的 Java 代码目录；{@code null} = 生成到临时目录后丢弃
     */
    static Outcome export(Path luban, Path conf, String target, Path out, Path codeDir) {
        if (!Files.isRegularFile(conf)) {
            throw new IllegalArgumentException("找不到 luban.conf：" + conf);
        }
        Path tmp = out.resolveSibling(out.getFileName() + ".tmp");
        cleanDirectory(tmp);
        try {
            Files.createDirectories(tmp);
        } catch (IOException e) {
            throw new IllegalStateException("建不了临时目录：" + tmp, e);
        }

        List<String> command = new ArrayList<>();
        command.add(luban.toString());
        command.add("--conf");
        command.add(conf.toString());
        command.add("-t");
        command.add(target);
        command.add("-c");
        command.add("java-json");
        command.add("-d");
        command.add("json");
        command.add("-x");
        command.add("outputDataDir=" + tmp);

        // java-json 代码目标要求 outputCodeDir 必须存在，即使这次只导数据。
        Path codeOut = codeDir;
        Path tempCode = null;
        if (codeOut == null) {
            try {
                tempCode = Files.createTempDirectory("luban-code-");
            } catch (IOException e) {
                throw new IllegalStateException("建不了临时代码目录", e);
            }
            codeOut = tempCode;
        }
        command.add("-x");
        command.add("outputCodeDir=" + codeOut.toAbsolutePath().normalize());
        if (Files.isDirectory(conf.getParent().resolve("Templates"))) {
            command.add("--customTemplateDir=" + conf.getParent().resolve("Templates"));
        }

        LubanProcess.Result result;
        try {
            result = LubanProcess.exec(luban, command, luban.getParent());
        } finally {
            if (tempCode != null) {
                cleanDirectory(tempCode);
            }
        }

        if (result.exitCode() != 0) {
            cleanDirectory(tmp);
            return new Outcome(EXIT_FAILED, result.output(), List.of());
        }

        List<ConfigManifest.Entry> entries = buildEntries(tmp);
        if (entries.isEmpty()) {
            cleanDirectory(tmp);
            return new Outcome(EXIT_FAILED, result.output()
                    + System.lineSeparator()
                    + "[LubanExport] 导出成功但没有任何 *.json 产物，拒绝生成空清单", List.of());
        }
        ConfigManifest.write(tmp, entries);
        replaceDirectory(tmp, out);
        return new Outcome(EXIT_OK, result.output(), List.copyOf(entries));
    }

    /** 扫临时目录里的产物，生成清单行（表名由文件名反推）。 */
    static List<ConfigManifest.Entry> buildEntries(Path dir) {
        List<ConfigManifest.Entry> entries = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            List<Path> files = stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            for (Path file : files) {
                String fileName = file.getFileName().toString();
                Matcher m = DATA_FILE.matcher(fileName);
                if (!m.matches()) {
                    throw new IllegalStateException("产物文件名不符合 <模块>_tb<表名>.json 约定：" + fileName);
                }
                byte[] bytes = Files.readAllBytes(file);
                entries.add(new ConfigManifest.Entry(m.group(1), fileName,
                        ConfigManifest.sha256Hex(bytes), bytes.length));
            }
        } catch (IOException e) {
            throw new IllegalStateException("扫不了导出目录：" + dir, e);
        }
        return entries;
    }

    /** 产物文件名 → 表逻辑名；不符合约定返回 {@code null}。 */
    static String tableOf(String fileName) {
        Matcher m = DATA_FILE.matcher(fileName);
        return m.matches() ? m.group(1) : null;
    }

    /**
     * 定位 Luban。
     *
     * <p>包内可见：config-studio 的 Luban 后端复用同一套定位逻辑。各写一份必然漂移，
     * 而漂移的表现是「命令行能跑、页面跑不了」。
     */
    static Path resolveLuban(Path fromArg) {
        if (fromArg != null) {
            if (!Files.isRegularFile(fromArg)) {
                throw new IllegalArgumentException("--luban 指向的文件不存在：" + fromArg);
            }
            return fromArg.toAbsolutePath().normalize();
        }
        String exe = System.getenv("LUBAN_EXE");
        if (exe != null && !exe.isBlank()) {
            Path p = Path.of(exe);
            if (!Files.isRegularFile(p)) {
                throw new IllegalArgumentException("LUBAN_EXE 指向的文件不存在：" + p);
            }
            return p.toAbsolutePath().normalize();
        }
        String home = System.getenv("LUBAN_HOME");
        if (home != null && !home.isBlank()) {
            return resolveLubanHome(Path.of(home.trim()), "LUBAN_HOME");
        }
        Path configFile = findLubanConfigFile();
        if (configFile != null) {
            Properties props = new Properties();
            try (InputStream in = Files.newInputStream(configFile)) {
                props.load(in);
            } catch (IOException e) {
                throw new IllegalArgumentException("读取 Luban 配置失败：" + configFile, e);
            }
            String configuredExe = props.getProperty("luban.exe");
            if (configuredExe != null && !configuredExe.isBlank()) {
                Path p = resolveConfigPath(configFile, configuredExe);
                if (!Files.isRegularFile(p)) {
                    throw new IllegalArgumentException("配置文件 " + configFile
                            + " 的 luban.exe 指向的文件不存在：" + p);
                }
                return p.toAbsolutePath().normalize();
            }
            String configuredHome = props.getProperty("luban.home");
            if (configuredHome != null && !configuredHome.isBlank()) {
                return resolveLubanHome(resolveConfigPath(configFile, configuredHome),
                        "配置文件 " + configFile + " 的 luban.home");
            }
        }
        throw new IllegalArgumentException("找不到 Luban：请给 --luban=<Luban.exe 路径>，"
                + "或设置 LUBAN_EXE / LUBAN_HOME，或先运行 scripts/setup-luban.ps1 并配置 "
                + LOCAL_CONFIG_RELATIVE + "（Luban 是外部工具，不随仓库提交）");
    }

    /** 配置文件里的路径：绝对路径原样用，相对路径按配置文件所在目录解析（与 cwd 无关）。 */
    private static Path resolveConfigPath(Path configFile, String value) {
        Path p = Path.of(value.trim());
        if (p.isAbsolute()) {
            return p.normalize();
        }
        Path configDir = configFile.toAbsolutePath().normalize().getParent();
        return configDir == null ? p.normalize() : configDir.resolve(p).normalize();
    }

    /** 仓内本地配置文件相对仓库根的路径（类似 gm/gm-db.properties）。 */
    static final String LOCAL_CONFIG_RELATIVE = "tools/config-export/luban.properties";

    /**
     * 定位本机 Luban 配置文件：系统属性 {@code luban.config} 显式覆盖；否则从当前工作目录
     * 向上找 {@code tools/config-export/luban.properties}（当前目录就是该模块时也认
     * {@code ./luban.properties}）。找不到返回 {@code null}。
     */
    static Path findLubanConfigFile() {
        String override = System.getProperty("luban.config");
        if (override != null && !override.isBlank()) {
            Path p = Path.of(override);
            if (!Files.isRegularFile(p)) {
                throw new IllegalArgumentException("luban.config 指向的文件不存在：" + p);
            }
            return p.toAbsolutePath().normalize();
        }
        Path cursor = Path.of("").toAbsolutePath().normalize();
        while (cursor != null) {
            Path repoLayout = cursor.resolve(LOCAL_CONFIG_RELATIVE);
            if (Files.isRegularFile(repoLayout)) {
                return repoLayout.normalize();
            }
            Path fileName = cursor.getFileName();
            Path parentName = cursor.getParent() == null ? null : cursor.getParent().getFileName();
            if (fileName != null && "config-export".equals(fileName.toString())
                    && parentName != null && "tools".equals(parentName.toString())) {
                Path here = cursor.resolve("luban.properties");
                if (Files.isRegularFile(here)) {
                    return here.normalize();
                }
            }
            cursor = cursor.getParent();
        }
        return null;
    }

    private static Path resolveLubanHome(Path home, String source) {
        Path p = home.resolve("Luban").resolve("Luban.exe");
        if (!Files.isRegularFile(p)) {
            p = home.resolve("Luban.exe");
        }
        if (!Files.isRegularFile(p)) {
            throw new IllegalArgumentException(source + " 下找不到 Luban.exe：" + home);
        }
        return p.toAbsolutePath().normalize();
    }

    static void cleanDirectory(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(dir)) {
            List<Path> paths = stream.sorted(Comparator.reverseOrder()).toList();
            for (Path path : paths) {
                Files.deleteIfExists(path);
            }
        } catch (IOException e) {
            throw new IllegalStateException("清空目录失败：" + dir, e);
        }
    }

    /** 用新目录整体替换旧目录（先删旧再改名）。 */
    private static void replaceDirectory(Path fresh, Path target) {
        cleanDirectory(target);
        try {
            Files.createDirectories(target.getParent() == null ? Path.of(".") : target.getParent());
            Files.move(fresh, target);
        } catch (IOException e) {
            throw new IllegalStateException("替换产物目录失败：" + target, e);
        }
    }

    /** 简易参数解析：只认 --key=value。 */
    private static final class Args {
        Path luban;
        Path conf = Path.of("export/luban/luban.conf");
        Path out = Path.of("common_conf/server");
        Path codeDir;
        String target = "server";

        static Args parse(String[] args) {
            Args parsed = new Args();
            for (String arg : args) {
                if (!arg.startsWith("--")) {
                    throw new IllegalArgumentException("不认识的参数（只接受 --key=value）：" + arg);
                }
                int eq = arg.indexOf('=');
                if (eq < 0) {
                    throw new IllegalArgumentException("参数缺少值（写法 --key=value）：" + arg);
                }
                String key = arg.substring(2, eq);
                String value = arg.substring(eq + 1);
                switch (key) {
                    case "luban" -> parsed.luban = Path.of(value);
                    case "conf" -> parsed.conf = Path.of(value);
                    case "out" -> parsed.out = Path.of(value);
                    case "code" -> parsed.codeDir = Path.of(value);
                    case "target" -> parsed.target = value;
                    default -> throw new IllegalArgumentException("不认识的参数：--" + key
                            + "（可用：--luban --conf --out --code --target）");
                }
            }
            return parsed;
        }
    }
}
