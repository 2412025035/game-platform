package com.zyd.game.config.export;

/**
 * <b>一块合并单元格</b>：行、列都是 1 起，含首含尾（与 Excel 的显示一致）。
 *
 * <p><b>为什么单独记下来，而不是读取时就报错</b>：合并是不是问题取决于<b>它在哪</b>。
 * 数据区里的合并会让除左上角外的格子读成空（数据丢失），必须报；
 * 而表头上方一行标题的合并完全无害。读取器不知道数据从第几行开始（那是描述符说的），
 * 所以它只记录，由 {@link ConfigChecker} 按描述符判断。
 *
 * <p><b>并发</b>：不可变。
 *
 * @param firstRow    起始行（1 起）
 * @param lastRow     结束行（1 起）
 * @param firstColumn 起始列（1 起）
 * @param lastColumn  结束列（1 起）
 */
public record MergedRegion(int firstRow, int lastRow, int firstColumn, int lastColumn) {

    /** 这块合并是否与给定的数据区（行范围）有交集。 */
    public boolean intersectsData(int dataStartRow, int lastRowNumber) {
        return lastRow >= dataStartRow && firstRow <= lastRowNumber;
    }

    /** 这块合并是否盖住了「中文列名行」的多个列（那会让列名丢失）。 */
    public boolean coversLabelRow(int labelRow) {
        return firstRow <= labelRow && lastRow >= labelRow && lastColumn > firstColumn;
    }
}
