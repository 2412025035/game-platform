package com.zyd.game.gameserver.zone.merge;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>独立实体表的合服迁移器</b>：覆盖 {@code COPY_BY_GLOBAL_ID} / {@code COPY_WITH_UNIQUE_RENAME} /
 * {@code KEEP_ORIGINAL_ZONE}。
 *
 * <h2>怎么搬</h2>
 * 按 {@code orderByColumn} 分页读源库（{@code SELECT * ... ORDER BY ... LIMIT ? OFFSET ?}），
 * 逐行按策略改写后<b>批量</b>插入目标库（{@code INSERT ... VALUES (?, ?)} + {@code batch}）。
 * 源与目标是两个独立实例，所以分页读源库不会受「边读边写目标」影响 ——
 * 若在同一张表上边读边写，{@code OFFSET} 会跳过或重复行。
 *
 * <h2>三条策略的差别</h2>
 * <ul>
 *   <li>{@code COPY_BY_GLOBAL_ID}：主键全局唯一，原样搬；{@code zoneIdColumn} 改写成目标单元 id；</li>
 *   <li>{@code COPY_WITH_UNIQUE_RENAME}：同上，且 {@code uniqueNameColumn} 在目标已存在时
 *       改成 {@code <原名>.S<源单元id>}（仍冲突就追加序号）；</li>
 *   <li>{@code KEEP_ORIGINAL_ZONE}：<b>不改写</b> {@code zoneIdColumn} —— 这些事实属于「当时那个服」，
 *       合服后仍要能看出它来自哪个区（开服首杀、历史纪录）。</li>
 * </ul>
 *
 * <h2>为什么改名是「加后缀」而不是「截断加数字」</h2>
 * 截断会让两个不同的实体看起来像同一个（{@code 天下第一帮} 与 {@code 天下第一帮主} 截断后可能相同），
 * 玩家看到的是「我的公会名变了、还和别人的重名」。加 {@code .S<源单元id>} 至少保留了
 * 「它来自哪个服」这条信息，且必然不冲突（同一单元内原名唯一）。
 *
 * <p><b>并发</b>：无状态（列名不可变），可被多张表复用。
 */
public final class CopyTableMerger implements ZoneTableMerger {

    private final String zoneIdColumn;

    private final String uniqueNameColumn;

    private final String orderByColumn;

    /**
     * @param zoneIdColumn     单元 id 列名；{@code null} 表示这张表没有单元列（不参与改写）
     * @param uniqueNameColumn 服内唯一名列名；{@code null} 表示不做改名（仅
     *                         {@code COPY_WITH_UNIQUE_RENAME} 必须提供）
     * @param orderByColumn    分页排序列名（必须是稳定的唯一列，通常是主键）
     */
    public CopyTableMerger(String zoneIdColumn, String uniqueNameColumn, String orderByColumn) {
        this.zoneIdColumn = zoneIdColumn == null ? null
                : ZoneMergeSqls.identifier(zoneIdColumn, "CopyTableMerger");
        this.uniqueNameColumn = uniqueNameColumn == null ? null
                : ZoneMergeSqls.identifier(uniqueNameColumn, "CopyTableMerger");
        this.orderByColumn = ZoneMergeSqls.identifier(orderByColumn, "CopyTableMerger");
    }

    @Override
    public TableMergeResult merge(ZoneMergeParticipant participant, SqlExecutor sourceDb,
                                  SqlExecutor targetDb, ZoneMergeContext context) {
        ZoneMergePolicy policy = participant.policy();
        boolean rewriteZone;
        boolean renameUnique;
        switch (policy) {
            case COPY_BY_GLOBAL_ID:
                rewriteZone = true;
                renameUnique = false;
                break;
            case COPY_WITH_UNIQUE_RENAME:
                rewriteZone = true;
                renameUnique = true;
                break;
            case KEEP_ORIGINAL_ZONE:
                rewriteZone = false;
                renameUnique = false;
                break;
            default:
                throw new IllegalStateException("<CopyTableMerger> 策略不属于拷贝类：table="
                        + participant.tableName() + " policy=" + policy.name()
                        + "。键值类要用 KvCounterTableMerger，排他竞争类要用 SettleAndResetTableMerger");
        }
        if (rewriteZone && zoneIdColumn == null) {
            throw new IllegalStateException("<CopyTableMerger> 该策略要改写单元列，但没有配置 zoneIdColumn：table="
                    + participant.tableName() + " policy=" + policy.name());
        }
        if (renameUnique && uniqueNameColumn == null) {
            throw new IllegalStateException("<CopyTableMerger> COPY_WITH_UNIQUE_RENAME 必须配置 uniqueNameColumn：table="
                    + participant.tableName());
        }

        String table = participant.tableName();
        int batchSize = context.batchSize();
        long offset = 0L;
        long rowsRead = 0L;
        long rowsWritten = 0L;
        long renamed = 0L;
        while (true) {
            AtomicReference<List<String>> columnsRef = new AtomicReference<List<String>>();
            List<Object[]> page = sourceDb.query(
                    "SELECT * FROM " + table + " ORDER BY " + orderByColumn + " LIMIT ? OFFSET ?",
                    rs -> readRow(rs, columnsRef),
                    Integer.valueOf(batchSize), Long.valueOf(offset));
            if (page.isEmpty()) {
                break;
            }
            List<String> columns = columnsRef.get();
            int zoneIndex = rewriteZone ? indexOf(columns, zoneIdColumn, table) : -1;
            int nameIndex = renameUnique ? indexOf(columns, uniqueNameColumn, table) : -1;

            List<Object[]> batchArgs = new ArrayList<Object[]>(page.size());
            for (Object[] row : page) {
                if (rewriteZone) {
                    row[zoneIndex] = Integer.valueOf(context.targetUnitId());
                }
                if (renameUnique) {
                    String name = (String) row[nameIndex];
                    if (nameTaken(targetDb, table, name)) {
                        row[nameIndex] = freeName(targetDb, table, name, context.sourceUnitId());
                        renamed++;
                    }
                }
                batchArgs.add(row);
            }
            targetDb.batch(ZoneMergeSqls.insertSql(table, columns), batchArgs);
            rowsRead += page.size();
            rowsWritten += batchArgs.size();
            offset += page.size();
            if (page.size() < batchSize) {
                break;
            }
        }
        String note = "按 " + orderByColumn + " 分页拷贝 " + rowsWritten + " 行"
                + (renameUnique ? "，其中重名改名 " + renamed + " 个" : "")
                + (rewriteZone ? "，单元列改写为目标 " + context.targetUnitId() : "，保留原单元列");
        return new TableMergeResult(table, policy, rowsRead, rowsWritten, note);
    }

    private static Object[] readRow(ResultSet rs, AtomicReference<List<String>> columnsRef) throws SQLException {
        List<String> columns = columnsRef.get();
        if (columns == null) {
            columns = columnNames(rs.getMetaData());
            columnsRef.set(columns);
        }
        Object[] row = new Object[columns.size()];
        for (int i = 0; i < row.length; i++) {
            row[i] = rs.getObject(i + 1);
        }
        return row;
    }

    private static List<String> columnNames(ResultSetMetaData metadata) throws SQLException {
        int count = metadata.getColumnCount();
        List<String> columns = new ArrayList<String>(count);
        for (int i = 1; i <= count; i++) {
            columns.add(metadata.getColumnName(i));
        }
        return Collections.unmodifiableList(columns);
    }

    private static int indexOf(List<String> columns, String column, String table) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).equalsIgnoreCase(column)) {
                return i;
            }
        }
        throw new IllegalStateException("<CopyTableMerger> 表里没有这一列：table=" + table
                + " column=" + column + " 实际列=" + columns + "（表结构与迁移器配置对不上）");
    }

    private boolean nameTaken(SqlExecutor targetDb, String table, String name) {
        return targetDb.queryString("SELECT " + uniqueNameColumn + " FROM " + table
                + " WHERE " + uniqueNameColumn + " = ?", name).isPresent();
    }

    private String freeName(SqlExecutor targetDb, String table, String name, int sourceUnitId) {
        String base = name + ".S" + sourceUnitId;
        for (int attempt = 1; attempt <= 100; attempt++) {
            String candidate = attempt == 1 ? base : base + attempt;
            if (!nameTaken(targetDb, table, candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("<CopyTableMerger> 改名 100 次仍冲突：table=" + table
                + " name=" + name + "（同一源单元改名后又撞名，说明目标库里已有同名历史数据，需要人工确认）");
    }
}
