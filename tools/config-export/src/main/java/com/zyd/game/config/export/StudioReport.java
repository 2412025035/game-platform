package com.zyd.game.config.export;

import com.zyd.game.config.problem.ConfigProblem;

import java.nio.file.Path;
import java.util.List;

/**
 * <b>config-studio 的对外数据形状</b>：扫描、校验、导出、发布都返回这里定义的记录。
 *
 * <h2>为什么单独成类</h2>
 * 这些记录原本嵌在旧描述符后端里。旧路径删掉之后，HTTP 层与页面仍然需要同一组形状
 * （前端产物已提交，改形状就要重建前端），所以把它们提出来，与「谁生产它们」解耦。
 *
 * <h2>为什么 {@code descriptor} 字段名保留</h2>
 * 它是单元标识（Luban 下是数据表文件路径），页面原样回传。为了不动前端产物，
 * 字段名保持旧名 —— 这是**线上契约**，改名要连带改前端与哈希守卫。
 *
 * <p><b>并发</b>：全部是不可变记录。
 */
public final class StudioReport {

    private StudioReport() {
    }

    /**
     * 一个可导出的单元。
     *
     * @param descriptor 单元标识（页面回传的路径）
     * @param tableName  表逻辑名（展示用）
     * @param workbook   源文件（展示用）
     * @param products   该单元产出的逻辑表名
     */
    public record WorkbookItem(Path descriptor, String tableName, Path workbook, List<String> products) {
    }

    /** 一个单元的校验报告。 */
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
     * @param table   逻辑表名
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

    /**
     * 产物清单里的一条（页面展示用）。
     *
     * @param table  逻辑表名
     * @param file   文件名
     * @param rows   行数
     * @param sha256 内容哈希
     */
    public record ManifestEntry(String table, String file, int rows, String sha256) {
    }

    /**
     * 一次导出的结果。
     *
     * @param files        写出的文件
     * @param manifest     清单文件
     * @param entries      清单条目
     * @param changedTables 内容有变化的表
     * @param deltas       每张表的差异
     */
    public record ExportReport(List<Path> files, Path manifest, List<ManifestEntry> entries,
                               List<String> changedTables, List<TableDelta> deltas) {
    }
}
