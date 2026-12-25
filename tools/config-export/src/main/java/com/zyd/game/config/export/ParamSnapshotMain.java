package com.zyd.game.config.export;

import com.google.gson.JsonObject;
import com.zyd.game.config.params.ParamEntry;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>把运营参数表（Excel）导出成 {@code params.jsonl}</b>。
 *
 * <h2>它补的是哪一段</h2>
 * {@code ParamPublishMain} 只<b>读</b> {@code params.jsonl} 生成增量 SQL，但在此之前
 * 「这份快照从哪来」没有答案 —— 于是运营参数只能手工拼 JSON。本工具补上这一段：
 * 策划在 Excel 里维护键值，导出成快照，再交给发布工具。
 *
 * <h2>Excel 格式（表头在第 1 行，按<b>中文列名</b>定位）</h2>
 * <pre>
 * 表     | 键              | 值    | 说明（可选）
 * activity | openCost       | 200   | 活动开启消耗
 * item     | flushIntervalMs| 1200  | 刷库间隔
 * </pre>
 * 「表」是逻辑表名（与 {@code config_param.TableName} 一致），「键」表内唯一。
 * 按列名而不是列号定位，插一列不会让整张表错位。
 *
 * <h2>为什么产物要排序</h2>
 * 同一份 Excel 两次导出必须逐字节相同，否则「这次多了哪一行」在 diff 里看不出来。
 * 所以按 {@code (表, 键)} 升序写出。
 *
 * <h2>为什么值一律当字符串</h2>
 * 与 {@code ConfigParamBase} 同一条：存储层不猜类型。Excel 里的数字读出来是
 * {@code 200} 还是 {@code 200.0} 取决于单元格格式，替它决定类型会在改语义时被迫改表。
 *
 * <p><b>公式单元格</b>：POI 6.0.0 起 {@link DataFormatter} 默认返回公式缓存值；这里显式调用
 * {@code setUseCachedValuesForFormulaCells(false)} 保持升级前行为 —— 导出公式文本（如
 * {@code A1+B1}）而不是缓存计算结果，避免同表导出值在依赖升级后悄悄变化。
 *
 * <p><b>并发</b>：一次进程一个调用。
 */
public final class ParamSnapshotMain {

    /** 退出码：成功。 */
    public static final int EXIT_OK = 0;
    /** 退出码：表里有问题（重复键、空表名/键、缺列）。 */
    public static final int EXIT_FAILED = 1;
    /** 退出码：参数或读取失败。 */
    public static final int EXIT_USAGE = 2;

    private static final String COLUMN_TABLE = "表";
    private static final String COLUMN_KEY = "键";
    private static final String COLUMN_VALUE = "值";

    private ParamSnapshotMain() {
    }

    public static void main(String[] args) {
        int code;
        try {
            code = run(args);
        } catch (IllegalArgumentException e) {
            System.err.println("[ParamSnapshot] 参数错误：" + e.getMessage());
            code = EXIT_USAGE;
        } catch (IOException e) {
            System.err.println("[ParamSnapshot] 读取失败：" + e.getMessage());
            code = EXIT_USAGE;
        }
        System.exit(code);
    }

    static int run(String[] args) throws IOException {
        Path xlsx = null;
        String sheetName = null;
        Path out = Path.of("params.jsonl");
        boolean checkOnly = false;
        for (String arg : args) {
            if (!arg.startsWith("--")) {
                throw new IllegalArgumentException("不认识的参数：" + arg);
            }
            int eq = arg.indexOf('=');
            String key = eq < 0 ? arg.substring(2) : arg.substring(2, eq);
            String value = eq < 0 ? "" : arg.substring(eq + 1);
            switch (key) {
                case "xlsx" -> xlsx = Path.of(value);
                case "sheet" -> sheetName = value;
                case "out" -> out = Path.of(value);
                case "check" -> checkOnly = true;
                default -> throw new IllegalArgumentException("不认识的参数：--" + key
                        + "（可用：--xlsx --sheet --out --check）");
            }
        }
        if (xlsx == null) {
            throw new IllegalArgumentException("必须给 --xlsx=<运营参数表.xlsx>");
        }
        if (!Files.isRegularFile(xlsx)) {
            throw new IllegalArgumentException("找不到 Excel：" + xlsx);
        }

        List<ParamEntry> rows = read(xlsx, sheetName);
        if (!checkOnly) {
            writeJsonl(out, rows);
            System.out.println("[ParamSnapshot] 已写出 " + rows.size() + " 条到 "
                    + out.toAbsolutePath().normalize());
        } else {
            System.out.println("[ParamSnapshot] 校验通过，共 " + rows.size() + " 条（未写文件）");
        }
        return EXIT_OK;
    }

    /**
     * 读 Excel 并校验。
     *
     * @param xlsx      运营参数表
     * @param sheetName Sheet 名；{@code null} = 第一个
     * @return 已排序、无重复的参数行
     * @throws IllegalArgumentException 表头缺列 / 空表名 / 空键 / 重复键
     */
    static List<ParamEntry> read(Path xlsx, String sheetName) throws IOException {
        try (InputStream in = Files.newInputStream(xlsx);
             Workbook workbook = WorkbookFactory.create(in)) {
            Sheet sheet = sheetName == null || sheetName.isBlank()
                    ? workbook.getSheetAt(0)
                    : workbook.getSheet(sheetName);
            if (sheet == null) {
                throw new IllegalArgumentException("找不到 Sheet「" + sheetName + "」");
            }
            Row header = sheet.getRow(sheet.getFirstRowNum());
            if (header == null) {
                throw new IllegalArgumentException("表头是空的：" + xlsx);
            }
            DataFormatter formatter = new DataFormatter();
            // POI 6.0.0 起公式单元格默认改用缓存值；显式关闭以保持升级前行为（返回公式文本），
            // 避免运营参数表含公式时导出值在升级后悄悄变化。
            formatter.setUseCachedValuesForFormulaCells(false);
            Map<String, Integer> columns = readHeader(formatter, header);
            int tableCol = require(columns, COLUMN_TABLE);
            int keyCol = require(columns, COLUMN_KEY);
            int valueCol = require(columns, COLUMN_VALUE);

            List<ParamEntry> rows = new ArrayList<>();
            Map<String, Integer> seen = new HashMap<>();
            for (int i = header.getRowNum() + 1; i <= sheet.getLastRowNum(); i++) {
                Row row = sheet.getRow(i);
                if (row == null) {
                    continue;
                }
                String table = text(formatter, row, tableCol);
                String key = text(formatter, row, keyCol);
                String value = text(formatter, row, valueCol);
                if (table.isEmpty() && key.isEmpty() && value.isEmpty()) {
                    continue;
                }
                int excelRow = i + 1;
                if (table.isEmpty()) {
                    throw new IllegalArgumentException("第 " + excelRow + " 行：「表」不能为空");
                }
                if (key.isEmpty()) {
                    throw new IllegalArgumentException("第 " + excelRow + " 行：「键」不能为空");
                }
                String id = table + "." + key;
                Integer previous = seen.putIfAbsent(id, excelRow);
                if (previous != null) {
                    throw new IllegalArgumentException("「" + id + "」重复：第 " + previous
                            + " 行与第 " + excelRow + " 行；一个键只能有一行");
                }
                try {
                    rows.add(new ParamEntry(table, key, value));
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("第 " + excelRow + " 行：" + e.getMessage(), e);
                }
            }
            rows.sort(Comparator.comparing(ParamEntry::table).thenComparing(ParamEntry::key));
            return rows;
        }
    }

    private static Map<String, Integer> readHeader(DataFormatter formatter, Row header) {
        Map<String, Integer> columns = new HashMap<>();
        for (int c = header.getFirstCellNum(); c < header.getLastCellNum(); c++) {
            Cell cell = header.getCell(c);
            if (cell == null) {
                continue;
            }
            String name = formatter.formatCellValue(cell).trim();
            if (!name.isEmpty()) {
                columns.put(name, c);
            }
        }
        return columns;
    }

    private static int require(Map<String, Integer> columns, String name) {
        Integer index = columns.get(name);
        if (index == null) {
            throw new IllegalArgumentException("表头缺少「" + name + "」列；现有列：" + columns.keySet());
        }
        return index;
    }

    private static String text(DataFormatter formatter, Row row, int column) {
        Cell cell = row.getCell(column);
        return cell == null ? "" : formatter.formatCellValue(cell).trim();
    }

    /** 写出 JSONL（包内可见：用例要验证「两次导出逐字节相同」）。 */
    static void writeJsonl(Path out, List<ParamEntry> rows) throws IOException {
        Path parent = out.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        StringBuilder sb = new StringBuilder();
        for (ParamEntry row : rows) {
            JsonObject object = new JsonObject();
            object.addProperty("table", row.table());
            object.addProperty("key", row.key());
            object.addProperty("value", row.value());
            sb.append(object).append('\n');
        }
        Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
    }
}
