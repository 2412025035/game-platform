package com.zyd.game.engine.demo.tools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * <b>注释风格进度报告</b>：按文件统计「注释块数 / 含人称标记的块数」，把
 * 「注释把话写清楚、并给出证据」这条约定里<b>唯一能量化的那一小块</b>变成可重跑的清单。
 *
 * <h2>为什么写这个工具</h2>
 * 这条约定（见 {@code .github/copilot-instructions.md} 一·一）覆盖 {@code game-platform/} 下
 * 四百多个文件、约两万七千行注释。<b>靠人肉"凭印象改完了没有"必然漂移</b> ——
 * 而我在这个仓库里已经为"散文式清单会过期"付过代价（差异清单、README 数字都漂过）。
 *
 * <h2>它判什么、不判什么</h2>
 * <ul>
 *   <li><b>判</b>：一个注释块里<b>有没有人称标记</b>（我 / 咱 / 我们）。这只是<b>粗略线索</b>；</li>
 *   <li><b>不判</b>：写得好不好、有没有说清原因 —— 那是评审的事，工具判不了。
 *       我也不打算用一个正则去假装能判："我"字堆出来的空洞注释比不写更糟。</li>
 * </ul>
 * <b>2026-10-23 修订</b>：这条约定已从「一律第一人称」改为「把话写清楚 + 给证据」，
 * 所以本工具的占比<b>不是验收标准</b>，只是"哪些文件还没被人动过"的线索。
 * 教训来自实测：按这个指标逐块改写，十几轮全花在措辞上，而「为什么 / 实测数字 / 失效条件」没有同步增加。
 *
 * 所以输出是<b>进度表</b>，不是"通过/失败"，也不要把它做成会红的用例 ——
 * 那等于把构建永久钉在失败上，只会被绕过。
 *
 * <h2>用法</h2>
 * <pre>
 * java -cp &lt;engine-demo + 依赖&gt; com.zyd.game.engine.demo.tools.CommentStyleReport \
 *      --root=<repo>\platform [--top=30] [--out=comment-style-report.tsv]
 * </pre>
 * 缺 {@code --root} 时按"从当前目录往上找 {@code game-platform/pom.xml}"推断 ——
 * 我不想让使用者每次手打绝对路径，但<b>找不到时直接报错</b>（猜错会让这个工具安静地报"0 个文件"，
 * 那种"看起来跑成功了"的空报告比报错更坏）。
 *
 * <h2>为什么直写 {@code System.out}</h2>
 * 这是<b>报告出口</b>（仓库约定的例外之一）：结果要能重定向存档、能被 grep。
 * 走日志框架会带时间/级别前缀，反而不好解析。
 */
public final class CommentStyleReport {

    /** 人称标记：命中任意一个就计入「含人称标记」，只作粗略线索（判据见类注释「它判什么、不判什么」）。 */
    private static final String[] FIRST_PERSON_MARKERS = {"我", "咱"};

    /** 一个文件的统计：只记「块数 / 含人称标记的块数」，用来看哪些文件还没被人动过。 */
    private record FileStat(String module, String relativePath, int blocks, int withFirstPerson) {
        int missing() {
            return blocks - withFirstPerson;
        }
    }

    private CommentStyleReport() {
    }

    public static void main(String[] args) throws IOException {
        Path root = null;
        int top = 30;
        Path out = null;
        for (String arg : args) {
            if (arg.startsWith("--root=")) {
                root = Path.of(arg.substring("--root=".length()));
            } else if (arg.startsWith("--top=")) {
                top = Integer.parseInt(arg.substring("--top=".length()).trim());
            } else if (arg.startsWith("--out=")) {
                out = Path.of(arg.substring("--out=".length()));
            } else {
                throw new IllegalArgumentException("只支持 --root= / --top= / --out=，收到：" + arg);
            }
        }
        if (root == null) {
            root = locatePlatformDir();
        }
        if (!Files.isDirectory(root)) {
            throw new IllegalArgumentException("--root 不是目录：" + root.toAbsolutePath());
        }

        List<FileStat> stats = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(root)) {
            for (Path file : (Iterable<Path>) stream
                    .filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !p.toString().contains("target"))
                    ::iterator) {
                stats.add(analyze(root, file));
            }
        }

        int files = stats.size();
        int blocks = stats.stream().mapToInt(FileStat::blocks).sum();
        int converted = stats.stream().mapToInt(FileStat::withFirstPerson).sum();
        int filesClean = (int) stats.stream().filter(s -> s.missing() == 0).count();

        System.out.println("=== 注释人称标记线索（非验收标准，见规则一·一 2026-10-23 修订） ===");
        System.out.println("根目录   : " + root.toAbsolutePath());
        System.out.println("文件数   : " + files + "（每块都含人称标记：" + filesClean + "）");
        System.out.println("注释块数 : " + blocks + "（含人称标记：" + converted + "，"
                + percent(converted, blocks) + "）");
        System.out.println();
        System.out.println("含人称标记最少的 " + Math.min(top, files) + " 个文件：");
        List<FileStat> worst = new ArrayList<>(stats);
        worst.sort(Comparator.comparingInt(FileStat::missing).reversed()
                .thenComparing(FileStat::relativePath));
        int shown = 0;
        for (FileStat stat : worst) {
            if (stat.missing() <= 0 || shown >= top) {
                break;
            }
            System.out.printf(Locale.ROOT, "  %-10s %-4d/%-4d  %s%n",
                    stat.module(), stat.withFirstPerson(), stat.blocks(), stat.relativePath());
            shown++;
        }

        if (out != null) {
            List<String> lines = new ArrayList<>();
            lines.add("module\tfile\tblocks\twithFirstPerson\tmissing");
            for (FileStat stat : worst) {
                lines.add(stat.module() + "\t" + stat.relativePath() + "\t" + stat.blocks() + "\t"
                        + stat.withFirstPerson() + "\t" + stat.missing());
            }
            Files.write(out, lines, StandardCharsets.UTF_8);
            System.out.println();
            System.out.println("明细已写入：" + out.toAbsolutePath());
        }
    }

    /**
     * 统计一个文件的注释块。
     * <p>
     * <b>我怎么切块</b>：{@code /** … *&#47;} 从开头到结尾算一块；连续的 {@code //} 行算一块
     * （遇到非注释行结束）。这样"一块"对应"一段思路"，比按行数统计更接近
     * "这条约定要求改写的最小单位"—— 我关心的是"这段说清原因了没有"，不是"改了几行"。
     */
    private static FileStat analyze(Path root, Path file) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        int blocks = 0;
        int withFirstPerson = 0;
        boolean inJavadoc = false;
        StringBuilder current = new StringBuilder();
        for (String raw : lines) {
            String line = raw.trim();
            if (inJavadoc) {
                current.append(line).append('\n');
                if (line.contains("*/")) {
                    inJavadoc = false;
                    blocks++;
                    if (hasFirstPerson(current.toString())) {
                        withFirstPerson++;
                    }
                    current.setLength(0);
                }
                continue;
            }
            if (line.startsWith("/**")) {
                inJavadoc = true;
                current.append(line).append('\n');
                if (line.contains("*/") && line.length() > 4) {
                    // 我把"一行写完的 javadoc"单独结束：它没有后续行来触发结束，
                    // 不在这里记一块就会整块漏统计（漏统计比多统计更坏，它让进度看起来比实际好）。
                    inJavadoc = false;
                    blocks++;
                    if (hasFirstPerson(current.toString())) {
                        withFirstPerson++;
                    }
                    current.setLength(0);
                }
                continue;
            }
            if (line.startsWith("//")) {
                current.append(line).append('\n');
                continue;
            }
            // 我在这里把攒着的 // 块结束：连续 // 算一块（遇到非注释行结束），
            // 这样"一块"对应"一段思路"，而不是"一行" —— 约定要求改写的最小单位是后者。
            if (current.length() > 0) {
                blocks++;
                if (hasFirstPerson(current.toString())) {
                    withFirstPerson++;
                }
                current.setLength(0);
            }
        }
        if (current.length() > 0) {
            blocks++;
            if (hasFirstPerson(current.toString())) {
                withFirstPerson++;
            }
        }
        String relative = root.relativize(file).toString().replace('\\', '/');
        String module = relative.contains("/") ? relative.substring(0, relative.indexOf('/')) : relative;
        return new FileStat(module, relative, blocks, withFirstPerson);
    }

    private static boolean hasFirstPerson(String block) {
        for (String marker : FIRST_PERSON_MARKERS) {
            if (block.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private static String percent(int part, int total) {
        return total == 0 ? "n/a" : String.format(Locale.ROOT, "%.1f%%", part * 100.0 / total);
    }

    /**
     * 从当前目录往上找 game-platform 根；找不到就报错（不猜路径，猜错会静默跑空）。
     *
     * <p>按结构识别（{@code pom.xml} + {@code engine/} + {@code base-util/}），不要求目录名是
     * {@code game-platform} —— 检出可以改名（2026-11-23）。
     */
    private static Path locatePlatformDir() {
        Path cursor = Path.of("").toAbsolutePath();
        for (Path p = cursor; p != null; p = p.getParent()) {
            Path candidate = p.resolve("game-platform");
            if (isPlatformRoot(candidate)) {
                return candidate;
            }
            if (isPlatformRoot(p)) {
                return p;
            }
        }
        throw new IllegalArgumentException("找不到 game-platform 目录：请用 --root=<game-platform 路径> 指定"
                + "（不猜路径 —— 猜错会让这个工具安静地报 0 个文件）");
    }

    private static boolean isPlatformRoot(Path dir) {
        return Files.isRegularFile(dir.resolve("pom.xml"))
                && Files.isRegularFile(dir.resolve("engine").resolve("pom.xml"))
                && Files.isRegularFile(dir.resolve("base-util").resolve("pom.xml"));
    }
}
