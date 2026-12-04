package com.zyd.game.config.export;

import com.zyd.game.config.schema.ConfigProblem;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * {@link XlsxSheetSource} 的用例：真实造一个 xlsx 再读回来。
 *
 * <p>重点在四种容易丢语义的单元格：<b>整数</b>（不能变成 1201015.0）、
 * <b>日期</b>（不能变成 46332.0）、<b>空串 vs 空格子</b>（不能合并成同一个值）、
 * <b>公式</b>（读缓存值但要报出来）。
 */
public class XlsxSheetSourceTest {

    private Path file;

    @After
    public void cleanup() throws IOException {
        if (file != null) {
            Files.deleteIfExists(file);
        }
    }

    private Path writeWorkbook(java.util.function.Consumer<XSSFWorkbook> filler) throws IOException {
        file = Files.createTempFile("config-export", ".xlsx");
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            filler.accept(wb);
            try (OutputStream out = Files.newOutputStream(file)) {
                wb.write(out);
            }
        }
        return file;
    }

    @Test
    public void 读字符串整数小数日期布尔与三种空() throws IOException {
        writeWorkbook(wb -> {
            Sheet sheet = wb.createSheet("道具");
            Row header = sheet.createRow(0);
            String[] labels = {"编号", "上限", "开始", "上架", "空串", "没填"};
            for (int i = 0; i < labels.length; i++) {
                header.createCell(i).setCellValue(labels[i]);
            }
            Row data = sheet.createRow(2);
            data.createCell(0).setCellValue(1201015);
            data.createCell(1).setCellValue(0.5);

            CellStyle dateStyle = wb.createCellStyle();
            dateStyle.setDataFormat(wb.getCreationHelper().createDataFormat().getFormat("yyyy-mm-dd"));
            Cell date = data.createCell(2);
            date.setCellValue(LocalDate.of(2026, 11, 25));
            date.setCellStyle(dateStyle);

            data.createCell(3).setCellValue(true);
            data.createCell(4).setCellValue("");
            // 第 6 列不创建 → 空格子
        });

        List<SheetGrid> grids = new XlsxSheetSource().read(file);

        assertEquals(1, grids.size());
        SheetGrid grid = grids.get(0);
        assertEquals("道具", grid.sheetName());
        assertEquals("编号", grid.cell(1, 1));
        assertEquals("1201015", grid.cell(3, 1));
        assertEquals("0.5", grid.cell(3, 2));
        assertEquals("2026-11-25", grid.cell(3, 3));
        assertEquals("true", grid.cell(3, 4));
        assertEquals("空串必须读成空串", "", grid.cell(3, 5));
        assertNull("没填的格子必须是 null", grid.cell(3, 6));
    }

    @Test
    public void 合并单元格被记录() throws IOException {
        writeWorkbook(wb -> {
            Sheet sheet = wb.createSheet("道具");
            sheet.createRow(0).createCell(0).setCellValue("编号");
            sheet.createRow(2).createCell(0).setCellValue("1");
            sheet.addMergedRegion(new CellRangeAddress(2, 2, 0, 1));
        });

        SheetGrid grid = new XlsxSheetSource().read(file).get(0);

        assertEquals(1, grid.mergedRegions().size());
        MergedRegion region = grid.mergedRegions().get(0);
        assertEquals(3, region.firstRow());
        assertEquals(3, region.lastRow());
        assertEquals(1, region.firstColumn());
        assertEquals(2, region.lastColumn());
    }

    @Test
    public void 公式单元格读缓存值并报一条问题() throws IOException {
        writeWorkbook(wb -> {
            Sheet sheet = wb.createSheet("道具");
            sheet.createRow(0).createCell(0).setCellValue("编号");
            Row data = sheet.createRow(2);
            data.createCell(0).setCellValue(2);
            data.createCell(1).setCellFormula("A3*10");
        });

        SheetGrid grid = new XlsxSheetSource().read(file).get(0);

        List<ConfigProblem> problems = grid.problems();
        assertEquals(problems.toString(), 1, problems.size());
        assertTrue(problems.get(0).message(), problems.get(0).message().contains("公式单元格"));
        assertEquals(3, problems.get(0).row());
    }

    @Test
    public void 多个公式单元格汇总成一条问题() throws IOException {
        writeWorkbook(wb -> {
            Sheet sheet = wb.createSheet("道具");
            sheet.createRow(0).createCell(0).setCellValue("编号");
            for (int r = 2; r < 5; r++) {
                Row row = sheet.createRow(r);
                row.createCell(0).setCellValue(r);
                row.createCell(1).setCellFormula("A" + (r + 1) + "*10");
            }
        });

        SheetGrid grid = new XlsxSheetSource().read(file).get(0);

        List<ConfigProblem> problems = grid.problems();
        assertEquals("三个公式应汇总成一条：" + problems, 1, problems.size());
        assertTrue(problems.get(0).message(), problems.get(0).message().contains("3 个公式单元格"));
        assertEquals(3, problems.get(0).row());
    }

    @Test
    public void 多个Sheet按工作簿顺序返回() throws IOException {
        writeWorkbook(wb -> {
            wb.createSheet("道具").createRow(0).createCell(0).setCellValue("编号");
            wb.createSheet("基础货币").createRow(0).createCell(0).setCellValue("编号");
            wb.createSheet("道具使用说明").createRow(0).createCell(0).setCellValue("说明");
        });

        List<SheetGrid> grids = new XlsxSheetSource().read(file);

        assertEquals(3, grids.size());
        assertEquals("道具", grids.get(0).sheetName());
        assertEquals("基础货币", grids.get(1).sheetName());
        assertEquals("道具使用说明", grids.get(2).sheetName());
    }
}
