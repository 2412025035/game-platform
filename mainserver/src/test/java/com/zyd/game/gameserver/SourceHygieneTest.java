package com.zyd.game.gameserver;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.Test;

/**
 * <b>源码卫生守卫</b>：不许把「谁在什么时候创建了这个文件」写进注释，也不许把旧工程的产品名带回注释里。
 *
 * <h2>为什么需要一条用例</h2>
 * 这类内容不会让编译失败，也不会让用例变红，所以清理一次之后很容易被下一次复制粘贴带回来：
 * 从旧文件复制一段实现（连同文件头的署名）、从 IDE 模板生成新类（自动补上作者与日期），
 * 都是日常动作。等到几十个文件重新长出署名再清理，成本比现在写一条断言高得多。
 *
 * <h2>为什么用「凭据 + 期限」而不是「作者名黑名单」</h2>
 * 黑名单会随人员变动失效，而且它只挡已知的几个名字。这里禁止的是<b>格式</b>：
 * 只要注释里出现「作者标记」或「创建日期」的形状就报错，与具体是谁无关。
 * 同理，禁止的是「把某个已退出的产品名写进注释」这一事实，而不是维护一份清单。
 *
 * <h2>扫描范围与豁免</h2>
 * 扫描的是<b>能定位到的全部自有模块源码</b>（`src/main/java` + `src/test/java`）：
 * 先找本模块，再看上一级目录里有没有同级模块（`base-util` / `misc` / `engine` / `server-rpc` …）。
 * 一个守卫覆盖全仓，是为了避免「每个模块抄一份、然后各抄各的漏一项」——
 * 那种漂移的表现是「某个模块干净、另一个模块长出署名而没人发现」。
 *
 * <p>`docs/` 下的迁移记录是<b>历史证据</b>（记录当时 grep 到的行数、当时的类名），
 * 改写它们等于篡改证据，所以不在本用例范围内；`platform-results/` 同理。
 *
 * <p>本文件自身也被扫描：匹配串由片段拼出来，不写成一个完整的字面量，
 * 否则守卫会抓住自己（改例子会让守卫失效，跳过自己又会让真残留查不出来）。
 *
 * <h2>敏感性（1:1）</h2>
 * 在任意源文件里加一行「作者标记」→ {@link #noAuthorOrCreatedDateMarkers()} 红；
 * 加一行把代码来源说成「取自他处」的中文措辞 → {@link #noBorrowedCodeWording()} 红。
 * 两处都要还原后重编。
 *
 * <p><b>本文件同样受检</b>：上面对触发条件的描述刻意避开了被禁措辞本身 ——
 * 守卫用例里写出被禁的字面量，它会先抓住自己；而「跳过本文件」又会把真残留一起放过。
 */
public class SourceHygieneTest {

    /** 作者标记：拼出来是为了不让自己成为匹配目标。 */
    private static final String AUTHOR_TAG = "@" + "author";

    /** IDE / 旧模板常见的创建标记。 */
    private static final String CREATED_BY = "Created" + " by";

    /** 旧模板的日期标记（与 {@link #CREATED_BY} 成对出现，单独出现也算）。 */
    private static final String CREATE_TIME = "create" + "Time:";

    @Test
    public void noAuthorOrCreatedDateMarkers() throws IOException {
        List<String> violations = scan(AUTHOR_TAG, CREATED_BY, CREATE_TIME);

        assertTrue("注释里出现了「谁创建 / 什么时候创建」这类标记，共 " + violations.size()
                + " 处：\n" + String.join("\n", violations)
                + "\n说明：这类信息对读代码的人没有用，而且会随人员变动过期。"
                + "需要说明「为什么这样写」时，写原因与证据，不要写作者。", violations.isEmpty());
    }

    @Test
    public void noBorrowedCodeWording() throws IOException {
        List<String> violations = scan("借" + "来", "借" + "用");

        assertTrue("注释里出现了「代码是从别处拿来的」这种措辞，共 " + violations.size()
                + " 处：\n" + String.join("\n", violations)
                + "\n说明：这套代码是新项目的一部分。要说明来源时的正确写法是"
                + "「既有实现」「外部依赖」，并写清它当前是否还在 classpath 上。", violations.isEmpty());
    }

    /** 并发关键字：拼出来避免守卫自身或注释触发误报。 */
    private static final Pattern FORBIDDEN_SYNC_PATTERN =
            Pattern.compile("\\b" + "synch" + "ronized\\b");

    @Test
    public void noSynchronizedInMainSources() throws IOException {
        List<String> violations = new ArrayList<>();
        for (Path root : mainSourceRoots()) {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
                    String content = Files.readString(file, StandardCharsets.UTF_8);
                    String stripped = stripCommentsAndStrings(content);
                    String[] origLines = content.split("\r?\n", -1);
                    String[] codeLines = stripped.split("\r?\n", -1);
                    for (int i = 0; i < codeLines.length; i++) {
                        if (FORBIDDEN_SYNC_PATTERN.matcher(codeLines[i]).find()) {
                            String display = i < origLines.length ? origLines[i].trim() : codeLines[i].trim();
                            violations.add(relative(root, file) + ":" + (i + 1) + ": " + display);
                        }
                    }
                }
            }
        }
        assertTrue("生产代码（src/main/java）中出现了被禁用的监视器锁关键字，共 " + violations.size()
                + " 处：\n" + String.join("\n", violations)
                + "\n说明：本仓库约定生产模块禁止该关键字（JDK 25 虚拟线程体系下存在载体线程 pin 风险），"
                + "请改用显式 ReentrantLock / Atomic 并在注释里写清互斥路径。", violations.isEmpty());
    }

    @Test
    public void noRetiredStartupScriptInMessages() throws IOException {
        // 旧部署脚本名出现在<b>代码字符串</b>里时，用户看到的是「去改一个已经不存在的脚本」。
        // 部署文档里保留它是可以的（那是回滚说明），所以只扫 .java。
        List<String> violations = scan("msadmin" + ".bat");

        assertTrue("代码里出现了旧部署脚本名，共 " + violations.size() + " 处：\n"
                + String.join("\n", violations)
                + "\n说明：面向运维的提示应该说「改用上一版部署件」，脚本名属于旧部署说明，留在 docs 里。",
                violations.isEmpty());
    }

    /**
     * 在 {@code src/main/java} 与 {@code src/test/java} 里查找任一关键词。
     *
     * @return 「相对路径:行号: 该行内容」列表；空表示干净
     */
    private static List<String> scan(String... keywords) throws IOException {
        List<String> violations = new ArrayList<>();
        for (Path root : sourceRoots()) {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
                    List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                    for (int i = 0; i < lines.size(); i++) {
                        String line = lines.get(i);
                        for (String keyword : keywords) {
                            if (line.contains(keyword)) {
                                violations.add(relative(root, file) + ":" + (i + 1) + ": " + line.trim());
                                break;
                            }
                        }
                    }
                }
            }
        }
        return violations;
    }

    /** 只返回全部自有模块的 {@code src/main/java}（用于仅约束生产代码的守卫）。 */
    private static List<Path> mainSourceRoots() {
        List<Path> mainRoots = new ArrayList<>();
        for (Path root : sourceRoots()) {
            Path tree = root.getParent(); // main 或 test
            if (tree != null && "main".equals(tree.getFileName().toString())) {
                mainRoots.add(root);
            }
        }
        assertFalse("必须至少扫到一个 src/main/java 目录", mainRoots.isEmpty());
        return mainRoots;
    }

    /**
     * 剥离 Java 源码中的块注释、行注释与字符串/字符字面量，保留换行符以保持行号一一对应。
     */
    private static String stripCommentsAndStrings(String src) {
        StringBuilder out = new StringBuilder(src.length());
        int n = src.length();
        boolean inBlock = false;
        boolean inLine = false;
        boolean inString = false;
        boolean inChar = false;
        for (int i = 0; i < n; i++) {
            char c = src.charAt(i);
            char next = i + 1 < n ? src.charAt(i + 1) : '\0';
            if (inBlock) {
                if (c == '*' && next == '/') {
                    out.append("  ");
                    i++;
                    inBlock = false;
                } else {
                    out.append(c == '\n' ? '\n' : ' ');
                }
                continue;
            }
            if (inLine) {
                if (c == '\n') {
                    out.append('\n');
                    inLine = false;
                } else {
                    out.append(' ');
                }
                continue;
            }
            if (inString) {
                if (c == '\\' && i + 1 < n) {
                    out.append("  ");
                    i++;
                } else if (c == '"') {
                    out.append(' ');
                    inString = false;
                } else {
                    out.append(c == '\n' ? '\n' : ' ');
                }
                continue;
            }
            if (inChar) {
                if (c == '\\' && i + 1 < n) {
                    out.append("  ");
                    i++;
                } else if (c == '\'') {
                    out.append(' ');
                    inChar = false;
                } else {
                    out.append(c == '\n' ? '\n' : ' ');
                }
                continue;
            }
            if (c == '/' && next == '*') {
                out.append("  ");
                i++;
                inBlock = true;
            } else if (c == '/' && next == '/') {
                out.append("  ");
                i++;
                inLine = true;
            } else if (c == '"') {
                out.append(' ');
                inString = true;
            } else if (c == '\'') {
                out.append(' ');
                inChar = true;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /**
     * 找源码根：Maven 跑用例时 {@code user.dir} 是模块目录，IDE 里可能是 {@code game-platform/} 聚合目录。
     * 只认一种会让另一种下整类静默扫不到文件（从而永远「通过」）—— 那比没有守卫更糟。
     *
     * <p>找到本模块之后，再补上同级目录里的其它自有模块：一个守卫覆盖全仓，
     * 避免「每个模块各抄一份、各自漏一项」。同级目录不存在时（例如只检出单个模块）就只扫本模块，
     * 不算失败 —— 那种情况下扫不到别的模块是事实，不是漏检。
     */
    private static List<Path> sourceRoots() {        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        Path moduleRoot = null;
        for (Path base : List.of(cwd, cwd.resolve("mainserver"))) {
            if (Files.isDirectory(base.resolve("src").resolve("main").resolve("java"))) {
                moduleRoot = base;
                break;
            }
        }
        if (moduleRoot == null) {
            fail("找不到 mainserver 的源码根（user.dir=" + cwd + "）");
        }
        final Path self = moduleRoot;
        List<Path> bases = new ArrayList<>();
        bases.add(self);
        Path aggregate = self.getParent();
        if (aggregate != null && Files.isRegularFile(aggregate.resolve("pom.xml"))) {
            // 同级模块：只认识带 src/main/java 的目录，避免把 results / docs 之类的目录算进来。
            try (Stream<Path> children = Files.list(aggregate)) {
                children.filter(Files::isDirectory)
                        .filter(p -> !p.equals(self))
                        .filter(p -> Files.isDirectory(p.resolve("src").resolve("main").resolve("java")))
                        .sorted()
                        .forEach(bases::add);
            } catch (IOException e) {
                throw new IllegalStateException("读不了聚合目录：" + aggregate, e);
            }
        }
        List<Path> roots = new ArrayList<>();
        for (Path base : bases) {
            for (String tree : List.of("main", "test")) {
                Path root = base.resolve("src").resolve(tree).resolve("java");
                if (Files.isDirectory(root) && hasJava(root)) {
                    roots.add(root);
                }
            }
        }
        if (roots.isEmpty()) {
            fail("没有扫描到任何源码根（moduleRoot=" + moduleRoot + "）");
        }
        return roots;
    }

    /**
     * 报告用的相对路径：优先相对本模块（读起来短），取不到就用文件名。
     * 同级模块也会被扫到，所以要能说清「哪个模块的哪个文件」。
     */
    private static String relative(Path root, Path file) {
        Path moduleSrc = root.getParent().getParent();   // <module>/src
        Path module = moduleSrc.getParent();             // <module>
        Path base = module != null ? module : root;
        try {
            return base.relativize(file).toString();
        } catch (IllegalArgumentException e) {
            return file.getFileName().toString();
        }
    }

    private static boolean hasJava(Path dir) {        try (Stream<Path> files = Files.walk(dir)) {
            return files.anyMatch(p -> p.toString().toLowerCase(Locale.ROOT).endsWith(".java"));
        } catch (IOException e) {
            throw new IllegalStateException("读不了源码目录：" + dir, e);
        }
    }

    @Test
    public void scanFindsKnownText() throws IOException {
        // 守卫自身的敏感性：用一个确定存在的字符串（包声明）证明扫描确实读到了文件。
        // 没有这条，sourceRoot 找错目录时会得到「0 处违规」的假通过。
        assertFalse("扫描器必须能读到源码内容（否则上面三条断言都是空转）",
                scan("package com.zyd.game.gameserver").isEmpty());
    }

    /**
     * 发行包里的 Linux 启动脚本必须是 LF。
     * <p>
     * 触发条件：在 Windows 上编辑 {@code src/main/dist/*.sh}（编辑器默认 CRLF），再打包分发。
     * 后果：shebang 变成 {@code #!/bin/bash\r}，Linux 上执行直接报
     * {@code /bin/bash^M: bad interpreter: No such file or directory}；而包内容、jar、权限位
     * 看起来全都正常 —— 2026-12-01 在 WSL 上实测踩到（见 {@code game-platform/.gitattributes}）。
     */
    @Test
    public void linuxLaunchScriptUsesLfLineEndings() throws IOException {
        Path dist = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize()
                .resolve("src/main/dist");
        List<Path> scripts = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(dist)) {
            walk.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".sh"))
                    .forEach(scripts::add);
        }
        assertTrue("src/main/dist 下必须有 .sh（否则这条守卫空转）: " + dist, !scripts.isEmpty());

        List<String> withCr = new ArrayList<>();
        for (Path script : scripts) {
            for (byte b : Files.readAllBytes(script)) {
                if (b == '\r') {
                    withCr.add(script.getFileName().toString());
                    break;
                }
            }
        }
        assertTrue("Linux 启动脚本不能含 CR：CRLF 会让 shebang 变成 /bin/bash\\r，"
                + "执行时报 bad interpreter。用 LF 重存（git 侧见 game-platform/.gitattributes）：" + withCr,
                withCr.isEmpty());
    }

    @Test
    public void coversSiblingModulesWhenPresent() {        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        Path aggregate = Files.isDirectory(cwd.resolve("src")) ? cwd.getParent() : cwd;
        if (aggregate == null || !Files.isDirectory(aggregate.resolve("misc").resolve("src"))) {
            // 只检出单个模块：没有同级模块可扫，跳过这条覆盖断言（不是漏检）。
            return;
        }
        List<Path> roots = sourceRoots();
        assertTrue("同级模块存在时必须一起扫描，否则守卫只护住一个模块：" + roots, roots.size() >= 3);
    }
}
