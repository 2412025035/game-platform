package com.zyd.game.config.export;

import com.zyd.game.config.params.ParamEntry;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * <b>运营参数表 → {@code params.jsonl}</b> 的用例：排序确定、重复键报行号、缺列报列名、可回读。
 *
 * <p>这些断言对应四类真实事故：
 * <ul>
 *   <li>两次导出字节不同 —— 快照 diff 里看不出「这次多了哪一行」；</li>
 *   <li>同一个键写了两行 —— 发布时后一行静默覆盖前一行；</li>
 *   <li>表头改过 / 少一列 —— 导出结果少一半参数，却「成功」；</li>
 *   <li>产物读不回来 —— 生成器与 {@code ParamPublishMain} 的格式漂移。</li>
 * </ul>
 */
public class ParamSnapshotMainTest {

    @Test
    public void readsAndSortsByTableThenKey() throws IOException {
        Path xlsx = workbook(
                new String[] {"表", "键", "值"},
                new String[] {"item", "zKey", "1"},
                new String[] {"activity", "bKey", "2"},
                new String[] {"activity", "aKey", "3"});

        List<ParamEntry> rows = ParamSnapshotMain.read(xlsx, null);

        assertEquals(3, rows.size());
        assertEquals("activity.aKey", rows.get(0).id());
        assertEquals("activity.bKey", rows.get(1).id());
        assertEquals("item.zKey", rows.get(2).id());
    }

    @Test
    public void rejectsDuplicateKeyAndNamesBothRows() throws IOException {
        Path xlsx = workbook(
                new String[] {"表", "键", "值"},
                new String[] {"activity", "openCost", "200"},
                new String[] {"activity", "openCost", "300"});
        try {
            ParamSnapshotMain.read(xlsx, null);
            fail("同一个 表.键 出现两行必须失败");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("activity.openCost"));
            assertTrue("要点出两行行号：" + e.getMessage(),
                    e.getMessage().contains("第 2 行") && e.getMessage().contains("第 3 行"));
        }
    }

    @Test
    public void rejectsMissingValueColumn() throws IOException {
        Path xlsx = workbook(new String[] {"表", "键"}, new String[] {"a", "b"});
        try {
            ParamSnapshotMain.read(xlsx, null);
            fail("缺「值」列必须失败");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("值"));
        }
    }

    @Test
    public void rejectsBlankTableOrKey() throws IOException {
        Path blankTable = workbook(new String[] {"表", "键", "值"}, new String[] {"", "k", "1"});
        try {
            ParamSnapshotMain.read(blankTable, null);
            fail("空表名必须失败");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("表"));
        }

        Path blankKey = workbook(new String[] {"表", "键", "值"}, new String[] {"t", "", "1"});
        try {
            ParamSnapshotMain.read(blankKey, null);
            fail("空键必须失败");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("键"));
        }
    }

    @Test
    public void writesDeterministicJsonlThatParamPublishCanReadBack() throws IOException {
        Path xlsx = workbook(
                new String[] {"表", "键", "值"},
                new String[] {"item", "b", "2"},
                new String[] {"activity", "a", "1"});
        List<ParamEntry> rows = ParamSnapshotMain.read(xlsx, null);

        Path first = Files.createTempFile("params-", ".jsonl");
        Path second = Files.createTempFile("params-", ".jsonl");
        write(first, rows);
        write(second, rows);
        assertArrayEquals("两次导出必须逐字节相同",
                Files.readAllBytes(first), Files.readAllBytes(second));

        List<ParamEntry> readBack = ParamSnapshots.readParams(first);
        assertEquals(rows, readBack);
    }

    @Test
    public void formulaCellKeepsFormulaTextInsteadOfCachedValue() throws IOException {
        Path file = Files.createTempFile("params-formula-", ".xlsx");
        try (Workbook wb = new XSSFWorkbook()) {
            Sheet sheet = wb.createSheet("运营参数");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("表");
            header.createCell(1).setCellValue("键");
            header.createCell(2).setCellValue("值");

            Row row = sheet.createRow(1);
            row.createCell(0).setCellValue("activity");
            row.createCell(1).setCellValue("formulaParam");
            Cell value = row.createCell(2);
            value.setCellFormula("1+2");
            wb.getCreationHelper().createFormulaEvaluator().evaluateFormulaCell(value);

            try (OutputStream out = Files.newOutputStream(file)) {
                wb.write(out);
            }
        }

        List<ParamEntry> rows = ParamSnapshotMain.read(file, null);

        assertEquals(1, rows.size());
        assertEquals("activity.formulaParam", rows.get(0).id());
        assertEquals("POI 6 默认会导出公式缓存值（3）；这里显式保持升级前行为，导出公式文本（1+2）",
                "1+2", rows.get(0).value());
    }

    private static void write(Path out, List<ParamEntry> rows) throws IOException {
        ParamSnapshotMain.writeJsonl(out, rows);
    }

    private static Path workbook(String[] header, String[]... dataRows) throws IOException {
        Path file = Files.createTempFile("params-", ".xlsx");
        try (Workbook wb = new XSSFWorkbook()) {
            Sheet sheet = wb.createSheet("运营参数");
            Row h = sheet.createRow(0);
            for (int c = 0; c < header.length; c++) {
                h.createCell(c).setCellValue(header[c]);
            }
            for (int r = 0; r < dataRows.length; r++) {
                Row row = sheet.createRow(r + 1);
                for (int c = 0; c < dataRows[r].length; c++) {
                    row.createCell(c).setCellValue(dataRows[r][c]);
                }
            }
            try (OutputStream out = Files.newOutputStream(file)) {
                wb.write(out);
            }
        }
        return file;
    }
}
