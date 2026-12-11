package com.zyd.game.gameserver.db;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.Test;

/**
 * <b>表名大小写守卫</b>：SQL 里引用的表名、以及按名字查元数据的字面量，都必须是小写。
 *
 * <h2>为什么需要一条用例</h2>
 * 本机 MySQL 是 Windows 版，{@code lower_case_table_names=1} —— 建表名被折叠成小写存进字典，
 * 于是 SQL 里写 {@code FROM ZoneUnit} 也能命中，<b>本机永远看不出问题</b>。
 * 换到 Linux（{@code =0}）后，字典里存的仍是小写，{@code FROM ZoneUnit} 会直接
 * {@code Table ... doesn't exist}；而 {@code SHOW TABLES LIKE 'ZoneMergeRecord'} 这类
 * 按名字查元数据的写法失败得更隐蔽（被当成「表不存在」而静默跳过）。
 *
 * <p>两个方向都已实测：本次把 27 个文件的 140 处驼峰表名改成小写之前，
 * {@code ZoneConfigRowTest} / {@code ZoneHotReloadWithRealDatabaseTest} / {@code ZoneLoaderTest}
 * 共 19 条在真实库上全红，报的正是 {@code Table '...zoneunit' doesn't exist}（SQL 写的是
 * {@code DELETE FROM ZoneUnit}）。改完 19 条全绿。
 *
 * <h2>为什么不直接扫「驼峰标识符」</h2>
 * 那会把列名一起抓住。MySQL 的<b>列名永远大小写不敏感</b>，{@code ZoneUnitId} 这种驼峰列
 * 在任何平台上都没有风险，改名只是噪音。所以本用例只认两种形状：
 * <ul>
 * <li>SQL 关键字（{@code FROM}/{@code INTO}/{@code UPDATE}/{@code TABLE}/{@code REPLACE}…）
 * 后面的标识符；</li>
 * <li>{@code SHOW TABLES LIKE} / {@code information_schema} 比较里的表名字面量。</li>
 * </ul>
 *
 * <h2>表名清单从哪来</h2>
 * 从 {@code db/schema} 与 {@code db/test-fixtures} 的 {@code CREATE TABLE} 收集，
 * 而不是硬编码一份清单 —— 新增表后不需要改用例，漏登记也不会让守卫失效。
 * {@code db/history} 不参与（那是退役脚本，按当时的名字保留是历史证据）。
 *
 * <p><b>敏感性（1:1）</b>：把任意一处 {@code FROM zoneunit} 改成 {@code FROM ZoneUnit} →
 * {@link #sqlTableNamesAreLowerCase()} 红；还原后绿。
 * 把 {@code tableExists(db, "zonemergerecord")} 改成驼峰 →
 * {@link #metadataLookupsUseLowercaseNames()} 红；还原后绿。
 */
public class SqlTableNameCaseTest {

    /** SQL 关键字后紧跟标识符；中间可能夹 IF NOT EXISTS / LOW_PRIORITY / IGNORE。 */
    private static final Pattern TABLE_REF = Pattern.compile(
            "(?i)\\b(FROM|INTO|UPDATE|TABLE|JOIN|REPLACE|TRUNCATE|ALTER|DROP)\\s+"
                    + "((?:IF\\s+NOT\\s+EXISTS\\s+|LOW_PRIORITY\\s+|IGNORE\\s+)*)"
                    + "(`?)([A-Za-z_][A-Za-z0-9_]*)\\3");

    /** 这些不是表名，是被 SQL 语法夹在关键字后面的词。 */
    private static final Set<String> NOT_TABLE = new LinkedHashSet<>(List.of(
            "if", "not", "exists", "set", "where", "select", "values", "value", "dual", "only",
            "ignore", "low_priority", "delayed", "high_priority", "quick", "sql_no_cache"));

    /** 按名字查元数据的两种写法：名字必须是库里真实的名字（lctn=0 下大小写敏感）。 */
    private static final Pattern METADATA_LOOKUP = Pattern.compile(
            "(?i)(?:SHOW\\s+TABLES\\s+LIKE\\s*|TABLE_NAME\\s*=\\s*)\\s*'([A-Za-z_][A-Za-z0-9_]*)'");

    /**
     * 把表名交给「按名字查元数据」的助手函数（本仓库是 {@code ZoneLoader} 的私有表存在性检查）。
     *
     * <p>为什么不靠 {@link #METADATA_LOOKUP} 覆盖：助手函数把名字拼进
     * {@code SHOW TABLES LIKE} 是在<b>方法体内部</b>完成的，调用点只有一个裸字面量，
     * 正则看不到拼接后的样子。这条规则补的正是这个缺口 ——
     * 敏感性验证时先漏掉的也是它（注入驼峰后 {@link #METADATA_LOOKUP} 那条仍然绿）。
     *
     * <p>这里刻意不写出完整的调用形态：本用例自身也在扫描范围内，写出可被匹配的示例会让它抓住自己，
     * 而「跳过本文件」会把真残留一起放过（改示例才是正确处置）。
     */
    private static final Pattern TABLE_NAME_HELPER = Pattern.compile(
            "\\btableExists\\s*\\(\\s*[A-Za-z_][A-Za-z0-9_]*\\s*,\\s*\"([A-Za-z_][A-Za-z0-9_]*)\"");

    @Test
    public void sqlTableNamesAreLowerCase() throws IOException {
        Set<String> known = knownTableNames();
        assertFalse("没有从 db/schema 或 db/test-fixtures 收集到任何表名 —— 守卫会永远通过，那是假绿",
                known.isEmpty());

        List<String> violations = new ArrayList<>();
        for (Path root : sourceRoots()) {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
                    List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                    for (int i = 0; i < lines.size(); i++) {
                        for (String literal : stringLiterals(lines.get(i))) {
                            Matcher m = TABLE_REF.matcher(literal);
                            while (m.find()) {
                                String name = m.group(4);
                                if (NOT_TABLE.contains(name.toLowerCase(Locale.ROOT))) {
                                    continue;
                                }
                                if (!known.contains(name.toLowerCase(Locale.ROOT))) {
                                    continue;
                                }
                                if (!name.equals(name.toLowerCase(Locale.ROOT))) {
                                    violations.add(relative(file) + ":" + (i + 1) + ": 表名 " + name
                                            + " 不是小写（SQL: " + literal.trim() + "）");
                                }
                            }
                        }
                    }
                }
            }
        }
        assertTrue("SQL 里出现了驼峰表名，共 " + violations.size() + " 处：\n"
                + String.join("\n", violations)
                + "\n说明：Windows 的 lower_case_table_names=1 会把建表名折叠成小写，"
                + "所以本机看不出问题；Linux（=0）上驼峰会直接 Table doesn't exist。"
                + "改成小写；列名不受此限（MySQL 列名永远大小写不敏感）。", violations.isEmpty());
    }

    @Test
    public void metadataLookupsUseLowercaseNames() throws IOException {
        List<String> violations = new ArrayList<>();
        for (Path root : sourceRoots()) {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
                    List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                    for (int i = 0; i < lines.size(); i++) {
                        String raw = lines.get(i);
                        // 助手函数调用要看<b>原始行</b>：字面量提取后只剩内容，看不到 tableExists( 这个外壳
                        Matcher helper = TABLE_NAME_HELPER.matcher(raw);
                        while (helper.find()) {
                            String name = helper.group(1);
                            if (!name.equals(name.toLowerCase(Locale.ROOT))) {
                                violations.add(relative(file) + ":" + (i + 1)
                                        + ": 交给 tableExists 的表名 " + name + " 不是小写（"
                                        + raw.trim() + "）");
                            }
                        }
                        for (String literal : stringLiterals(raw)) {
                            Matcher inline = METADATA_LOOKUP.matcher(literal);
                            while (inline.find()) {
                                String name = inline.group(1);
                                if (!name.equals(name.toLowerCase(Locale.ROOT))) {
                                    violations.add(relative(file) + ":" + (i + 1) + ": 元数据查询里的表名 "
                                            + name + " 不是小写（SQL: " + literal.trim() + "）");
                                }
                            }
                        }
                    }
                }
            }
        }
        assertTrue("按名字查元数据时用了驼峰表名，共 " + violations.size() + " 处：\n"
                + String.join("\n", violations)
                + "\n说明：SHOW TABLES LIKE 与 information_schema.TABLE_NAME 比较在 "
                + "lower_case_table_names=0 下是大小写敏感的，驼峰会让「表存在性检查」误判成"
                + "「表不存在」而静默跳过 —— 比直接报错更难查。", violations.isEmpty());
    }

    // ------------------------------------------------------------------ 表名清单

    /**
     * 从 {@code db/schema} 与 {@code db/test-fixtures} 的 {@code CREATE TABLE} 收集表名（小写）。
     *
     * <p>{@code db/history} 被排除：退役脚本应按当时的名字保留，改写它等于篡改迁移历史。
     */
    private static Set<String> knownTableNames() throws IOException {
        Path db = dbDirectory();
        Set<String> names = new LinkedHashSet<>();
        Pattern create = Pattern.compile(
                "(?i)CREATE\\s+TABLE(?:\\s+IF\\s+NOT\\s+EXISTS)?\\s+`?([A-Za-z_][A-Za-z0-9_]*)`?");
        for (String dir : List.of("schema", "test-fixtures")) {
            Path root = db.resolve(dir);
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".sql"))::iterator) {
                    String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                    Matcher m = create.matcher(text);
                    while (m.find()) {
                        names.add(m.group(1).toLowerCase(Locale.ROOT));
                    }
                }
            }
        }
        return names;
    }

    // ------------------------------------------------------------------ 源码定位

    /**
     * 找 {@code game-platform/db}：{@code user.dir} 是 mainserver 时上跳两级，
     * 是 {@code game-platform/} 聚合目录时直接用它下面的 {@code db}。
     *
     * <p>找不到就<b>失败</b>而不是返回空集合 —— 返回空会让「表名清单为空」表现为
     * 「所有 SQL 都不在清单里，于是零违规」，那是最难发现的假绿。
     */
    private static Path dbDirectory() {
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        for (Path base : List.of(cwd, cwd.getParent(), cwd.resolve("..").normalize())) {
            if (base == null) {
                continue;
            }
            Path candidate = base.resolve("db");
            if (Files.isDirectory(candidate.resolve("schema"))) {
                return candidate;
            }
            Path nested = base.resolve("game-platform").resolve("db");
            if (Files.isDirectory(nested.resolve("schema"))) {
                return nested;
            }
        }
        fail("找不到 game-platform/db（user.dir=" + cwd + "）：守卫扫不到建表脚本时会静默通过");
        return cwd;
    }

    /** 与 {@code SourceHygieneTest} 同口径：先找本模块，再补同级模块，一个守卫覆盖全仓。 */
    private static List<Path> sourceRoots() {
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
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
        List<Path> roots = new ArrayList<>();
        Path parent = moduleRoot.getParent();
        List<Path> candidates = new ArrayList<>();
        candidates.add(moduleRoot);
        if (parent != null && Files.isDirectory(parent)) {
            try (Stream<Path> siblings = Files.list(parent)) {
                candidates.addAll(siblings.filter(Files::isDirectory).sorted().collect(Collectors.toList()));
            } catch (IOException e) {
                // 同级目录读不到就只扫本模块：那是事实，不是漏检
            }
        }
        Set<Path> seen = new LinkedHashSet<>();
        for (Path base : candidates) {
            for (String tree : List.of("main", "test")) {
                Path root = base.resolve("src").resolve(tree).resolve("java");
                if (Files.isDirectory(root) && seen.add(root)) {
                    roots.add(root);
                }
            }
        }
        return roots;
    }

    /**
     * 取一行里的字符串字面量内容（处理普通字面量与转义）。
     *
     * <p>只取字面量是关键：注释与 javadoc 里提到表名是<b>散文</b>
     * （例如「{@code ZoneConfig} 一行都没有时抛异常」），机械要求小写会把说明改坏。
     */
    private static List<String> stringLiterals(String line) {
        List<String> out = new ArrayList<>();
        int i = 0;
        int n = line.length();
        while (i < n) {
            char c = line.charAt(i);
            if (c == '/' && i + 1 < n && (line.charAt(i + 1) == '/' || line.charAt(i + 1) == '*')) {
                break;
            }
            if (c == '"') {
                StringBuilder sb = new StringBuilder();
                int j = i + 1;
                while (j < n && line.charAt(j) != '"') {
                    if (line.charAt(j) == '\\' && j + 1 < n) {
                        sb.append(line.charAt(j + 1));
                        j += 2;
                        continue;
                    }
                    sb.append(line.charAt(j));
                    j++;
                }
                out.add(sb.toString());
                i = j + 1;
                continue;
            }
            i++;
        }
        return out;
    }

    private static String relative(Path file) {
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        try {
            return cwd.relativize(file.toAbsolutePath().normalize()).toString();
        } catch (IllegalArgumentException e) {
            return file.toString();
        }
    }

    /** 供用例自检：收集到的表名数量（防止清单为空导致假绿）。 */
    static Map<String, Integer> knownTableNameSample() throws IOException {
        Map<String, Integer> sample = new LinkedHashMap<>();
        for (String name : knownTableNames()) {
            sample.put(name, 1);
        }
        return sample;
    }
}
