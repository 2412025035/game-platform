package com.zyd.game.gameserver.zone.merge;

/**
 * <b>一张表的合服结果</b>：给运维/策划看的报表行。
 *
 * <p><b>为什么 {@code rowsWritten} 不等于 {@code rowsRead}</b>：{@code MERGE_KV_KEEP_TARGET} 下
 * 目标已有的键不写；{@code MERGE_KV_RESET} 只删不读。两个数字一起看才能判断
 * 「这张表是原样搬了，还是大部分被目标覆盖了」—— 只报一个总数会把这两种情况混成一样。
 *
 * <p><b>并发</b>：不可变。
 */
public final class TableMergeResult {

    private final String tableName;

    private final ZoneMergePolicy policy;

    private final long rowsRead;

    private final long rowsWritten;

    private final String note;

    public TableMergeResult(String tableName, ZoneMergePolicy policy, long rowsRead, long rowsWritten, String note) {
        this.tableName = tableName;
        this.policy = policy;
        this.rowsRead = rowsRead;
        this.rowsWritten = rowsWritten;
        this.note = note;
    }

    public String tableName() {
        return tableName;
    }

    public ZoneMergePolicy policy() {
        return policy;
    }

    /** 从源库读出的行数。 */
    public long rowsRead() {
        return rowsRead;
    }

    /** 对目标库产生的写操作数（插入/更新/删除）。 */
    public long rowsWritten() {
        return rowsWritten;
    }

    /** 一句话说明（例如「目标已有的键保留，源独有键补入 12 个」）。 */
    public String note() {
        return note;
    }

    @Override
    public String toString() {
        return "TableMergeResult[" + tableName + " " + policy.name()
                + " read=" + rowsRead + " written=" + rowsWritten
                + (note == null || note.isEmpty() ? "" : " " + note) + ']';
    }
}
