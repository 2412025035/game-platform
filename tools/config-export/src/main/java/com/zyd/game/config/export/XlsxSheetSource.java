package com.zyd.game.config.export;

import com.zyd.game.config.schema.ConfigProblem;
import org.apache.poi.EncryptedDocumentException;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.ss.util.CellRangeAddress;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * <b>用 POI 读 xlsx</b>：本模块唯一依赖 POI 的类。
 *
 * <h2>三种单元格必须分开处理</h2>
 * <ul>
 *   <li><b>空格子</b>（BLANK）→ {@code null}。它表示「没填」。</li>
 *   <li><b>空字符串</b>（STRING 且值为空）→ {@code ""}。它表示「填了空」。</li>
 *   <li><b>公式</b> → 读缓存值，同时报一条问题。配置表里用公式的后果是「策划看到 A、
 *       导出的是 B」：缓存值只有 Excel 自己算过才更新，用别的工具改过就可能是旧的。</li>
 * </ul>
 *
 * <h2>数字与日期</h2>
 * Excel 里所有数字都是 double，所以：
 * <ul>
 *   <li>整数值输出成不带小数点的字面量（{@code 1201015} 而不是 {@code 1201015.0}）；</li>
 *   <li>小数用 {@link BigDecimal#toPlainString()}，避免 {@code 1.0E7} 这种写法进产物；</li>
 *   <li>日期格式的单元格输出成 {@code yyyy-MM-dd}（{@code LocalDate.toString()}）。
 *       <b>这是有损的</b>：带时分秒的单元格会丢掉时间部分。配置表不该用日期时间，
 *       需要时应当在描述符里声明为 {@code string} 并规定格式。</li>
 * </ul>
 *
 * <h2>合并单元格</h2>
 * 只记录、不报错（见 {@link MergedRegion}）。除左上角外，合并区里的格子读出来都是
 * {@code null} —— 如果那块在数据区，就是静默的数据丢失。
 *
 * <p><b>并发</b>：无状态；每次调用新建 Workbook，可并发。
 */
public final class XlsxSheetSource implements SheetSource {

    @Override
    public List<SheetGrid> read(Path workbook) throws IOException {
        List<SheetGrid> grids = new ArrayList<>();
        try (Workbook wb = WorkbookFactory.create(workbook.toFile())) {
            String name = workbook.getFileName().toString();
            for (int index = 0; index < wb.getNumberOfSheets(); index++) {
                grids.add(readSheet(wb.getSheetAt(index), name));
            }
        } catch (EncryptedDocumentException e) {
            throw new IllegalArgumentException("工作簿有密码保护，读不了：" + workbook.toAbsolutePath(), e);
        }
        return grids;
    }

    private static SheetGrid readSheet(Sheet sheet, String workbookName) {
        String sheetName = sheet.getSheetName();
        List<ConfigProblem> problems = new ArrayList<>();
        List<MergedRegion> merged = new ArrayList<>();
        List<int[]> formulaCells = new ArrayList<>();

        for (CellRangeAddress region : sheet.getMergedRegions()) {
            merged.add(new MergedRegion(region.getFirstRow() + 1, region.getLastRow() + 1,
                    region.getFirstColumn() + 1, region.getLastColumn() + 1));
        }

        int lastRow = sheet.getLastRowNum();
        List<List<String>> rows = new ArrayList<>();
        for (int r = 0; r <= lastRow; r++) {
            Row row = sheet.getRow(r);
            int width = row == null ? 0 : row.getLastCellNum();
            List<String> values = new ArrayList<>(Math.max(width, 0));
            for (int c = 0; c < width; c++) {
                values.add(cellText(row.getCell(c), workbookName, sheetName, r + 1, c + 1,
                        problems, formulaCells));
            }
            rows.add(values);
        }

        // 公式**按表汇总成一条**：实测一张 188 行的表有 950 个公式单元格，
        // 逐个报会把真正的问题（越界、外键不存在）淹掉 —— 而它们的处理方式是同一个：
        // 要么改成常量，要么接受「读缓存值」这个前提。
        // 级别是 WARNING：缓存值通常就是对的，拦住导出会让真实文件永远导不出来。
        if (!formulaCells.isEmpty()) {
            int[] first = formulaCells.get(0);
            problems.add(ConfigProblem.warning(workbookName, sheetName, first[0], "", null,
                    "本 Sheet 有 " + formulaCells.size() + " 个公式单元格（首个在第 " + first[1]
                            + " 列）：读的是 Excel 的缓存值，换个工具改过表就可能过期。"
                            + "配置表建议填常量"));
        }
        return new SheetGrid(workbookName, sheetName, rows, problems, merged);
    }

    /**
     * 单元格 → 字符串。
     *
     * @return {@code null} = 空格子；{@code ""} = 空字符串；其它为原样值
     */
    private static String cellText(Cell cell, String workbook, String sheet, int excelRow,
                                   int excelColumn, List<ConfigProblem> problems,
                                   List<int[]> formulaCells) {
        if (cell == null) {
            return null;
        }
        CellType type = cell.getCellType();
        if (type == CellType.FORMULA) {
            formulaCells.add(new int[]{excelRow, excelColumn});
            type = cell.getCachedFormulaResultType();
        }
        switch (type) {
            case BLANK:
                return null;
            case STRING:
                return cell.getStringCellValue();
            case NUMERIC:
                if (DateUtil.isCellDateFormatted(cell)) {
                    return cell.getLocalDateTimeCellValue().toLocalDate().toString();
                }
                double value = cell.getNumericCellValue();
                if (value == Math.rint(value) && !Double.isInfinite(value)
                        && Math.abs(value) <= 9.007199254740992E15) {
                    return Long.toString((long) value);
                }
                return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
            case BOOLEAN:
                return Boolean.toString(cell.getBooleanCellValue());
            case ERROR:
                problems.add(new ConfigProblem(workbook, sheet, excelRow, "", null,
                        "错误单元格（#REF! / #DIV/0! 之类）：Excel 自己算不出这个值，导出无法使用"));
                return null;
            default:
                return null;
        }
    }
}
