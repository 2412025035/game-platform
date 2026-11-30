package com.zyd.game.config.export;

import com.zyd.game.config.schema.ConfigProblem;
import com.zyd.game.config.schema.DescriptorParser;
import com.zyd.game.config.schema.SheetDescriptor;
import com.zyd.game.config.schema.SheetSchema;
import com.zyd.game.config.schema.TableDescriptor;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>编排一次校验</b>：读描述符 → 读工作簿 → 逐 Sheet 绑定与校验 → 跨表校验 → 汇总。
 *
 * <h2>为什么要有这一层，而不是把流程写入 CLI</h2>
 * CLI 只是「参数 → 调用 → 打印」。流程放在这里，将来可视化界面（`config-studio`）
 * 可以直接调同一个入口，不必复制一遍顺序 —— 顺序错了（比如先跨表校验再单表校验）
 * 报出来的问题会互相矛盾。
 *
 * <h2>未声明的 Sheet 怎么处理</h2>
 * <b>跳过并列出</b>，不报错。工作簿里常有「道具使用说明」「获取途径」这类纯文档 Sheet，
 * 它们不该产出任何东西。跳过的名单会出现在结果里，所以「漏写了一个 Sheet 的声明」
 * 仍然看得见（配合清单里声明的产物数量，拼错的 Sheet 名也能被发现）。
 *
 * <h2>合并单元格的判定</h2>
 * 读取器只记录位置，这里按描述符判断：<b>落在数据区</b> → 报错（除左上角外读出来是空，
 * 就是静默的数据丢失）；<b>盖住中文列名行且跨列</b> → 报错（列名会丢）；
 * 表头上方的标题合并 → 忽略。
 *
 * <p><b>并发</b>：无状态，静态方法可并发调用。
 */
public final class ConfigChecker {

    private ConfigChecker() {
    }

    /**
     * 从描述符文件校验（工作簿路径按描述符里的 {@code workbook} 相对描述符所在目录解析）。
     *
     * @param descriptorFile 描述符 XML
     * @param source         读取端口
     * @return 结果（含全部问题与网格，供预览使用）
     * @throws IOException 描述符或工作簿读不了
     */
    public static Result check(Path descriptorFile, SheetSource source) throws IOException {
        TableDescriptor table = DescriptorParser.parse(descriptorFile);
        if (table.workbook() == null) {
            throw new IllegalArgumentException("描述符里没有写 workbook 属性，无法定位 xlsx（"
                    + descriptorFile + "）");
        }
        Path parent = descriptorFile.toAbsolutePath().getParent();
        Path workbook = parent == null ? Path.of(table.workbook()) : parent.resolve(table.workbook());
        return check(table, workbook, source);
    }

    /**
     * 用给定的描述符与工作簿校验。
     *
     * @param table    描述符
     * @param workbook xlsx 路径
     * @param source   读取端口
     * @return 结果
     * @throws IOException 工作簿读不了
     */
    public static Result check(TableDescriptor table, Path workbook, SheetSource source)
            throws IOException {
        List<SheetGrid> grids = source.read(workbook);
        List<ConfigProblem> problems = new ArrayList<>();
        List<String> skippedSheets = new ArrayList<>();
        Map<String, SheetSchema> schemasByTable = new LinkedHashMap<>();
        Map<String, SheetGrid> gridsByTable = new LinkedHashMap<>();

        for (SheetGrid grid : grids) {
            SheetDescriptor sheet = table.forSheet(grid.sheetName());
            if (sheet == null) {
                // 未声明的 Sheet 属于「这次不导的表」，它的读取期问题与本次无关 ——
                // 一并报出来会让报告里出现「你根本没声明的那张表有问题」这种噪音。
                skippedSheets.add(grid.sheetName());
                continue;
            }
            problems.addAll(grid.problems());
            reportMergedRegions(grid, sheet, problems);

            SchemaBinder.Result bound = SchemaBinder.bind(sheet, grid);
            problems.addAll(bound.problems());
            if (!bound.ok()) {
                continue;
            }
            problems.addAll(SheetValidator.validate(bound.schema(), grid));
            SheetSchema previous = schemasByTable.put(bound.schema().tableName(), bound.schema());
            if (previous != null) {
                problems.add(ConfigProblem.sheetLevel(grid.workbook(), grid.sheetName(),
                        "两个 Sheet 产出同一个 table「" + bound.schema().tableName()
                                + "」（另一个是「" + previous.sheetName() + "」）："
                                + "产物文件名会互相覆盖，必须给其中一个改 Sheet/@table"));
                continue;
            }
            gridsByTable.put(bound.schema().tableName(), grid);
        }

        problems.addAll(CrossSheetValidator.validate(schemasByTable, gridsByTable));

        return new Result(table, grids, schemasByTable, ConfigProblem.sorted(problems), skippedSheets);
    }

    private static void reportMergedRegions(SheetGrid grid, SheetDescriptor sheet,
                                            List<ConfigProblem> problems) {
        for (MergedRegion region : grid.mergedRegions()) {
            String range = "第 " + region.firstRow() + "-" + region.lastRow() + " 行、第 "
                    + region.firstColumn() + "-" + region.lastColumn() + " 列";
            if (region.intersectsData(sheet.dataStartRow(), grid.lastRowNumber())) {
                problems.add(new ConfigProblem(grid.workbook(), grid.sheetName(), region.firstRow(), "",
                        null, "数据区有合并单元格（" + range + "）：除左上角外读出来都是空，"
                        + "等于这几列的数据丢了。配置表不要用合并"));
            } else if (region.coversLabelRow(sheet.labelRow())) {
                problems.add(new ConfigProblem(grid.workbook(), grid.sheetName(), sheet.labelRow(), "",
                        null, "中文列名行有跨列合并（" + range + "）：合并区里除第一列外都没有列名，"
                        + "按列名定位会找不到这些列"));
            }
        }
    }

    /**
     * 一次校验的结果。
     *
     * @param table         描述符
     * @param grids         读到的全部网格（预览用）
     * @param schemas       绑定成功的表：产物名 → schema（导出用；按产物名唯一）
     * @param problems      全部问题（已排序；空表示通过）
     * @param skippedSheets 没有声明、被跳过的 Sheet（按工作簿顺序）
     */
    public record Result(TableDescriptor table, List<SheetGrid> grids,
                         Map<String, SheetSchema> schemas,
                         List<ConfigProblem> problems, List<String> skippedSheets) {

        public Result {
            schemas = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(schemas));
        }

        public boolean ok() {
            return problems.stream().noneMatch(ConfigProblem::isError);
        }

        /** 拦住导出的问题。 */
        public List<ConfigProblem> errors() {
            return problems.stream().filter(ConfigProblem::isError).toList();
        }

        /** 只报告、不拦导出的问题。 */
        public List<ConfigProblem> warnings() {
            return problems.stream().filter(p -> !p.isError()).toList();
        }

        /** 按 Sheet 名找网格（预览用）；找不到返回 {@code null}。 */
        public SheetGrid grid(String sheetName) {
            for (SheetGrid grid : grids) {
                if (grid.sheetName().equals(sheetName)) {
                    return grid;
                }
            }
            return null;
        }
    }
}
