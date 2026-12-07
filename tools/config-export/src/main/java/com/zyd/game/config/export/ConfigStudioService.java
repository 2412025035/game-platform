package com.zyd.game.config.export;

import com.zyd.game.config.schema.ConfigProblem;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * <b>config-studio 的业务层</b>：扫描描述符、校验一批工作簿、导出并给出差异摘要。
 *
 * <h2>粒度：一个 xlsx 一个单元，可以一次处理多个</h2>
 * 用户选的是一个<b>描述符目录</b>（里面是 {@code *.table.xml}），每个描述符指向一个工作簿。
 * 一次「校验 / 导出」处理选中的多个工作簿，产物写进同一个目录 —— 所以清单必须是
 * <b>一份</b>（见 {@link ConfigExporter#exportAll}）。
 *
 * <h2>为什么这层不碰 HTTP</h2>
 * 扫描、校验、导出、算差异都是纯函数（只依赖文件与 {@link SheetSource}），
 * 可以不起端口就用用例覆盖；HTTP 层只做「解析请求 → 调这里 → 写 JSON」。
 * 顺序（先全部校验、再写产物、清单最后）写在这里一处，CLI 与界面不会各写一遍。
 *
 * <p><b>并发</b>：无状态（{@link SheetSource} 每次新建工作簿读取器）；同一产物目录的导出
 * 由调用方串行化（这不是热路径）。
 */
public final class ConfigStudioService implements StudioBackend {

    private final SheetSource source;

    /** 生产构造：用 POI 读 xlsx。 */
    public ConfigStudioService() {
        this(new XlsxSheetSource());
    }

    /** 用例入口：注入读取端口（不必真的准备 xlsx）。 */
    ConfigStudioService(SheetSource source) {
        if (source == null) {
            throw new IllegalArgumentException("source 不能为 null");
        }
        this.source = source;
    }

    /**
     * 扫描描述符目录下的 {@code *.table.xml}（递归）。
     *
     * @param descriptorRoot 描述符根目录（例如 {@code platform/export}）
     * @return 工作簿清单，按描述符相对路径排序
     * @throws IOException 目录不存在 / 读不了
     */
    public List<WorkbookItem> scan(Path descriptorRoot) throws IOException {
        if (descriptorRoot == null || !Files.isDirectory(descriptorRoot)) {
            throw new IllegalArgumentException("描述符目录不存在：" + descriptorRoot
                    + "（要选放 *.table.xml 的目录，例如 platform/export）");
        }
        List<Path> descriptors;
        try (Stream<Path> stream = Files.walk(descriptorRoot)) {
            descriptors = stream
                    .filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".table.xml"))
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
        }
        List<WorkbookItem> items = new ArrayList<>(descriptors.size());
        for (Path descriptor : descriptors) {
            items.add(describe(descriptor));
        }
        return items;
    }

    /**
     * 校验一批工作簿。
     *
     * @param descriptors 描述符文件
     * @return 每个工作簿的报告（含全部问题）
     * @throws IOException 描述符或工作簿读不了
     */
    public CheckReport check(List<Path> descriptors) throws IOException {
        if (descriptors == null || descriptors.isEmpty()) {
            throw new IllegalArgumentException("没有选中任何工作簿");
        }
        List<WorkbookReport> reports = new ArrayList<>(descriptors.size());
        for (Path descriptor : descriptors) {
            ConfigChecker.Result result = ConfigChecker.check(descriptor, source);
            reports.add(new WorkbookReport(descriptor, result.table().table(),
                    workbookOf(descriptor, result), List.copyOf(new TreeSet<>(result.schemas().keySet())),
                    result.problems(), result.skippedSheets()));
        }
        return new CheckReport(List.copyOf(reports));
    }

    /**
     * 校验并导出（任一工作簿有错误就不写任何文件）。
     *
     * @param descriptors 描述符文件
     * @param outDir      产物目录
     * @return 导出结果 + 每张表的差异摘要
     * @throws IOException           读/写失败
     * @throws IllegalStateException 有错误、或产物名跨工作簿重复
     */
    public ExportReport export(List<Path> descriptors, Path outDir) throws IOException {
        if (outDir == null) {
            throw new IllegalArgumentException("产物目录不能为空");
        }
        List<ConfigChecker.Result> checked = new ArrayList<>(descriptors.size());
        for (Path descriptor : descriptors) {
            checked.add(ConfigChecker.check(descriptor, source));
        }
        // 先拍下导出前的产物（差异摘要要对比），再写。
        Map<String, List<String>> before = snapshot(outDir);
        ConfigExporter.Result exported = ConfigExporter.exportAll(checked, outDir);
        Map<String, List<String>> after = snapshot(outDir);
        return new ExportReport(exported, deltas(before, after));
    }

    /** 一个工作簿（描述符）的基本信息。 */
    public record WorkbookItem(Path descriptor, String tableName, Path workbook, List<String> products) {
    }

    /** 一个工作簿的校验报告。 */
    public record WorkbookReport(Path descriptor, String tableName, Path workbook, List<String> products,
                                 List<ConfigProblem> problems, List<String> skippedSheets) {

        /** 拦住导出的问题。 */
        public List<ConfigProblem> errors() {
            return problems.stream().filter(ConfigProblem::isError).toList();
        }

        /** 只报告、不拦导出的问题。 */
        public List<ConfigProblem> warnings() {
            return problems.stream().filter(p -> !p.isError()).toList();
        }
    }

    /** 一次校验的结果。 */
    public record CheckReport(List<WorkbookReport> workbooks) {

        public boolean ok() {
            return errorCount() == 0;
        }

        public int errorCount() {
            return workbooks.stream().mapToInt(report -> report.errors().size()).sum();
        }

        public int warningCount() {
            return workbooks.stream().mapToInt(report -> report.warnings().size()).sum();
        }
    }

    /**
     * 一张表的差异。
     *
     * @param table   产物名
     * @param oldRows 导出前的行数（文件不存在 = 0）
     * @param newRows 导出后的行数
     * @param added   新增的行数（按行文本集合差）
     * @param removed 删除的行数
     */
    public record TableDelta(String table, int oldRows, int newRows, int added, int removed) {

        /** 内容是否变了（含新增/删除文件）。 */
        public boolean changed() {
            return added > 0 || removed > 0 || oldRows != newRows;
        }
    }

    /** 一次导出的结果。 */
    public record ExportReport(ConfigExporter.Result result, List<TableDelta> deltas) {
    }

    // ------------------------------------------------------------------ 内部

    private WorkbookItem describe(Path descriptor) throws IOException {
        var table = com.zyd.game.config.schema.DescriptorParser.parse(descriptor);
        Path parent = descriptor.toAbsolutePath().getParent();
        Path workbook = table.workbook() == null ? null
                : (parent == null ? Path.of(table.workbook()) : parent.resolve(table.workbook()));
        List<String> products = table.sheets().stream()
                .map(com.zyd.game.config.schema.SheetDescriptor::table)
                .toList();
        return new WorkbookItem(descriptor, table.table(), workbook, products);
    }

    private static Path workbookOf(Path descriptor, ConfigChecker.Result result) {
        if (result.table().workbook() == null) {
            return null;
        }
        Path parent = descriptor.toAbsolutePath().getParent();
        return parent == null ? Path.of(result.table().workbook())
                : parent.resolve(result.table().workbook());
    }

    /** 产物目录里每张表的行（表名 → 行文本）。 */
    private static Map<String, List<String>> snapshot(Path outDir) throws IOException {
        Map<String, List<String>> tables = new LinkedHashMap<>();
        if (!Files.isDirectory(outDir)) {
            return tables;
        }
        try (Stream<Path> stream = Files.list(outDir)) {
            for (Path path : stream.sorted().toList()) {
                String name = path.getFileName().toString();
                if (!Files.isRegularFile(path) || !name.endsWith(".jsonl")
                        || ManifestWriter.FILE_NAME.equals(name)) {
                    continue;
                }
                tables.put(name.substring(0, name.length() - ".jsonl".length()),
                        Files.readAllLines(path, StandardCharsets.UTF_8));
            }
        }
        return tables;
    }

    private static List<TableDelta> deltas(Map<String, List<String>> before, Map<String, List<String>> after) {
        Set<String> tables = new LinkedHashSet<>(before.keySet());
        tables.addAll(after.keySet());
        List<TableDelta> deltas = new ArrayList<>(tables.size());
        for (String table : tables) {
            List<String> oldRows = before.getOrDefault(table, List.of());
            List<String> newRows = after.getOrDefault(table, List.of());
            Set<String> oldSet = new LinkedHashSet<>(oldRows);
            Set<String> newSet = new LinkedHashSet<>(newRows);
            int added = (int) newSet.stream().filter(line -> !oldSet.contains(line)).count();
            int removed = (int) oldSet.stream().filter(line -> !newSet.contains(line)).count();
            deltas.add(new TableDelta(table, oldRows.size(), newRows.size(), added, removed));
        }
        return List.copyOf(deltas);
    }
}
