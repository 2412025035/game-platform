package com.zyd.game.config.export;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.zyd.game.config.problem.ConfigProblem;
import com.zyd.game.config.runtime.ConfigManifest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * <b>config-studio 的 Luban 后端</b>：把一个 Luban 工程当作一次导出单元。
 *
 * <h2>「单元」只是页面上的选择项</h2>
 * 页面按「一个数据表一个单元」列出，但 Luban 是<b>整工程一次导出</b>（所有表共享 schema、
 * 跨表引用要一起看到）。所以选中任意一张就导出全部 —— 这是有意的：分表导出会得到
 * 互相不一致的外键。
 *
 * <h2>校验怎么做</h2>
 * Luban 没有单独的 check 模式（{@code java-json} 目标要求产物目录），所以 check = 导到临时目录后删除。
 * 表的规模只有几百行，这点开销可以接受；换来的是「校验与导出走同一条代码路径」。
 *
 * <p><b>并发</b>：无状态；{@link #export} 对同一输出目录的调用由 HTTP 层串行化（不是热路径）。
 */
public final class LubanStudioService implements StudioBackend {

    private final Path lubanExe;

    /** 生产构造：Luban 从环境变量定位（见 {@link LubanExportMain#resolveLuban(Path)}）。 */
    public LubanStudioService() {
        this(null);
    }

    /** 用例/显式构造：指定 Luban 可执行文件。 */
    public LubanStudioService(Path lubanExe) {
        this.lubanExe = lubanExe;
    }

    @Override
    public List<StudioReport.WorkbookItem> scan(Path root) throws IOException {
        Path conf = StudioBackends.findLubanConf(root);
        if (conf == null) {
            throw new IllegalArgumentException("这个目录不是 Luban 工程（找不到 luban.conf）：" + root);
        }
        Path dataDir = conf.getParent().resolve("Data");
        if (!Files.isDirectory(dataDir)) {
            throw new IllegalArgumentException("Luban 工程里没有 Data 目录：" + dataDir);
        }
        List<StudioReport.WorkbookItem> items = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(dataDir)) {
            List<Path> files = stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".xlsx"))
                    .filter(p -> !p.getFileName().toString().startsWith("__"))
                    .sorted()
                    .toList();
            for (Path file : files) {
                String stem = file.getFileName().toString();
                stem = stem.substring(0, stem.length() - ".xlsx".length());
                if (stem.startsWith("#")) {
                    stem = stem.substring(1);
                }
                items.add(new StudioReport.WorkbookItem(file, stem, file, List.of(stem)));
            }
        }
        return items;
    }

    @Override
    public StudioReport.CheckReport check(List<Path> units) throws IOException {
        Path conf = confFromUnits(units);
        Path tempOut = Files.createTempDirectory("luban-check-");
        try {
            LubanExportMain.Outcome outcome = LubanExportMain.export(
                    LubanExportMain.resolveLuban(lubanExe), conf, "server", tempOut, null);
            if (outcome.exitCode() == LubanExportMain.EXIT_OK) {
                List<StudioReport.WorkbookReport> reports = new ArrayList<>();
                for (Path unit : units) {
                    reports.add(new StudioReport.WorkbookReport(
                            unit, stem(unit), unit, List.of(stem(unit)), List.of(), List.of()));
                }
                return new StudioReport.CheckReport(List.copyOf(reports));
            }
            String detail = LubanProcess.truncate(outcome.output(), 4000);
            List<ConfigProblem> problems = List.of(new ConfigProblem(
                    conf.getFileName().toString(), "", 0, "", null,
                    "Luban 校验未通过：" + System.lineSeparator() + detail));
            Path unit = units.isEmpty() ? conf : units.get(0);
            return new StudioReport.CheckReport(List.of(
                    new StudioReport.WorkbookReport(unit, stem(unit), unit,
                            List.of(stem(unit)), problems, List.of())));
        } finally {
            LubanExportMain.cleanDirectory(tempOut);
        }
    }

    @Override
    public StudioReport.ExportReport export(List<Path> units, Path outDir) throws IOException {
        Path conf = confFromUnits(units);
        Map<String, List<String>> before = snapshot(outDir);
        LubanExportMain.Outcome outcome = LubanExportMain.export(
                LubanExportMain.resolveLuban(lubanExe), conf, "server", outDir, null);
        if (outcome.exitCode() != LubanExportMain.EXIT_OK) {
            throw new IllegalStateException("Luban 导出失败，产物未更新："
                    + System.lineSeparator() + LubanProcess.truncate(outcome.output(), 4000));
        }
        Map<String, List<String>> after = snapshot(outDir);
        List<StudioReport.TableDelta> deltas = deltas(before, after);

        List<Path> files = new ArrayList<>();
        List<StudioReport.ManifestEntry> entries = new ArrayList<>();
        for (ConfigManifest.Entry entry : ConfigManifest.read(outDir)) {
            Path file = outDir.resolve(entry.file());
            files.add(file);
            entries.add(new StudioReport.ManifestEntry(entry.table(), entry.file(),
                    rows(file), entry.sha256()));
        }
        Set<String> changed = new LinkedHashSet<>();
        for (StudioReport.TableDelta delta : deltas) {
            if (delta.changed()) {
                changed.add(delta.table());
            }
        }
        return new StudioReport.ExportReport(List.copyOf(files), outDir.resolve(ConfigManifest.FILE_NAME),
                List.copyOf(entries), List.copyOf(changed), deltas);
    }

    // ------------------------------------------------------------------ 内部

    private static Path confFromUnits(List<Path> units) {
        if (units == null || units.isEmpty()) {
            throw new IllegalArgumentException("没有选中任何数据表");
        }
        Path conf = StudioBackends.findLubanConf(units.get(0));
        if (conf == null) {
            throw new IllegalArgumentException("选中的文件不在 Luban 工程里（向上找不到 luban.conf）："
                    + units.get(0));
        }
        return conf;
    }

    private static String stem(Path path) {
        String name = path.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    /** 产物目录里每张表的数据（表逻辑名 → 每行的规范化 JSON 文本）。 */
    private static Map<String, List<String>> snapshot(Path dir) throws IOException {
        Map<String, List<String>> tables = new LinkedHashMap<>();
        if (!Files.isDirectory(dir)) {
            return tables;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            for (Path path : stream.sorted().toList()) {
                String name = path.getFileName().toString();
                if (!Files.isRegularFile(path) || !name.endsWith(".json")) {
                    continue;
                }
                String table = LubanExportMain.tableOf(name);
                if (table == null) {
                    continue;
                }
                tables.put(table, rowTexts(path));
            }
        }
        return tables;
    }

    private static List<String> rowTexts(Path file) throws IOException {
        JsonElement root = JsonParser.parseString(
                Files.readString(file, StandardCharsets.UTF_8));
        List<String> rows = new ArrayList<>();
        if (root.isJsonArray()) {
            for (JsonElement element : root.getAsJsonArray()) {
                rows.add(element.toString());
            }
        }
        return rows;
    }

    private static int rows(Path file) throws IOException {
        return rowTexts(file).size();
    }

    private static List<StudioReport.TableDelta> deltas(Map<String, List<String>> before,
                                                        Map<String, List<String>> after) {
        Set<String> tables = new LinkedHashSet<>(before.keySet());
        tables.addAll(after.keySet());
        List<StudioReport.TableDelta> deltas = new ArrayList<>(tables.size());
        for (String table : tables) {
            List<String> oldRows = before.getOrDefault(table, List.of());
            List<String> newRows = after.getOrDefault(table, List.of());
            Set<String> oldSet = new LinkedHashSet<>(oldRows);
            Set<String> newSet = new LinkedHashSet<>(newRows);
            int added = (int) newSet.stream().filter(line -> !oldSet.contains(line)).count();
            int removed = (int) oldSet.stream().filter(line -> !newSet.contains(line)).count();
            deltas.add(new StudioReport.TableDelta(table, oldRows.size(), newRows.size(),
                    added, removed));
        }
        return List.copyOf(deltas);
    }
}
