package com.zyd.game.gameserver.zone.merge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * <b>一次合服的搬运报表</b>：逐表结果 + 合计。
 *
 * <p><b>为什么报表要能整份打印</b>：合服是「源库随后删除」的操作，
 * 事后唯一能回答「这张表搬了没有」的就是这份报表。所以它必须自带源/目标单元 id
 * （脱离上下文也能读懂），并保留登记顺序（与预检报表的顺序一致，便于逐行对账）。
 *
 * <p><b>并发</b>：不可变。
 */
public final class ZoneMergeReport {

    private final int sourceUnitId;

    private final int targetUnitId;

    private final List<TableMergeResult> tables;

    public ZoneMergeReport(ZoneMergeContext context, List<TableMergeResult> tables) {
        this.sourceUnitId = context.sourceUnitId();
        this.targetUnitId = context.targetUnitId();
        this.tables = Collections.unmodifiableList(new ArrayList<TableMergeResult>(tables));
    }

    public int sourceUnitId() {
        return sourceUnitId;
    }

    public int targetUnitId() {
        return targetUnitId;
    }

    /** 逐表结果（登记顺序）。 */
    public List<TableMergeResult> tables() {
        return tables;
    }

    public long totalRowsRead() {
        long total = 0L;
        for (TableMergeResult result : tables) {
            total += result.rowsRead();
        }
        return total;
    }

    public long totalRowsWritten() {
        long total = 0L;
        for (TableMergeResult result : tables) {
            total += result.rowsWritten();
        }
        return total;
    }

    @Override
    public String toString() {
        return "ZoneMergeReport[unit " + sourceUnitId + " -> " + targetUnitId
                + " tables=" + tables.size()
                + " read=" + totalRowsRead() + " written=" + totalRowsWritten() + ']';
    }
}
