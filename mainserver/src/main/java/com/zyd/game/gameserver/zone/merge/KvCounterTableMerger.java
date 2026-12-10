package com.zyd.game.gameserver.zone.merge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>键值表（单服计数器 / 开关）的合服迁移器</b>：覆盖四种 {@code MERGE_KV_*} 策略。
 *
 * <h2>表结构约定</h2>
 * 一行 = {@code (zoneIdColumn, keyColumn, valueColumn[, carriedColumns...])}，
 * 其中 {@code (zoneId, key)} 是主键、{@code value} 是数值列。
 * 现网对应 {@code c_zonecounter}：{@code ZoneId / Key / Counter / ExpireDatetime}，
 * 因此常用装配是 {@code new KvCounterTableMerger("ZoneId", "Key", "Counter", "ExpireDatetime")}。
 *
 * <h2>四条策略各自做什么</h2>
 * <ul>
 *   <li>{@code MERGE_KV_SUM}：目标已有该键 → 值相加；没有 → 插入；</li>
 *   <li>{@code MERGE_KV_MAX}：目标已有 → 取较大值；没有 → 插入；</li>
 *   <li>{@code MERGE_KV_KEEP_TARGET}：目标已有 → 不动；没有 → 插入；</li>
 *   <li>{@code MERGE_KV_RESET}：<b>删掉目标单元的全部行</b>，源侧一行都不搬
 *       （合并时刻恰好是新周期起点，旧状态没有保留价值）。</li>
 * </ul>
 *
 * <h2>为什么整表读进内存</h2>
 * 键值表是「计数器 / 开关 / 对象存储」这类小表（每单元几十到几千行）。
 * 整表读入后按 key 合并，比「逐行 SELECT 目标再写」少一个数量级的往返；
 * 大表请用 {@link CopyTableMerger}（分批读写）。
 * 这个假设写在这里而不是留给读者猜 —— 若某天某张键值表长到百万行，这里会先吃内存。
 *
 * <h2>为什么写目标时把 zoneId 改写成目标单元 id</h2>
 * 「单服键值」的语义是「同一个键在两个单元各有一份」，合服后只剩目标单元一份，
 * 所以源行必须落到目标单元名下。改写而不是保留源 zoneId，否则合服后按目标单元查不到这些键。
 *
 * <p><b>并发</b>：无状态（列名不可变），可被多张表复用。
 */
public final class KvCounterTableMerger implements ZoneTableMerger {

    private final String zoneIdColumn;

    private final String keyColumn;

    private final String valueColumn;

    private final List<String> carriedColumns;

    /**
     * 不带附加列（只搬运 zoneId / key / value 三列）。
     *
     * @param zoneIdColumn 单元 id 列名（如 {@code ZoneId}）
     * @param keyColumn    键列名（如 {@code Key}）
     * @param valueColumn  数值列名（如 {@code Counter}）
     */
    public KvCounterTableMerger(String zoneIdColumn, String keyColumn, String valueColumn) {
        this(zoneIdColumn, keyColumn, valueColumn, Collections.<String>emptyList());
    }

    /**
     * @param zoneIdColumn    单元 id 列名（如 {@code ZoneId}）
     * @param keyColumn       键列名（如 {@code Key}）
     * @param valueColumn     数值列名（如 {@code Counter}）
     * @param carriedColumns  插入新行时从源行原样带过去、且只在插入时使用的列
     *                        （如 {@code ExpireDatetime}）；更新已有键时不动这些列
     */
    public KvCounterTableMerger(String zoneIdColumn, String keyColumn, String valueColumn,
                                String... carriedColumns) {
        this(zoneIdColumn, keyColumn, valueColumn, List.of(carriedColumns));
    }

    private KvCounterTableMerger(String zoneIdColumn, String keyColumn, String valueColumn,
                                 List<String> carriedColumns) {
        this.zoneIdColumn = ZoneMergeSqls.identifier(zoneIdColumn, "KvCounterTableMerger");
        this.keyColumn = ZoneMergeSqls.identifier(keyColumn, "KvCounterTableMerger");
        this.valueColumn = ZoneMergeSqls.identifier(valueColumn, "KvCounterTableMerger");
        List<String> copied = new ArrayList<String>(carriedColumns.size());
        for (String column : carriedColumns) {
            copied.add(ZoneMergeSqls.identifier(column, "KvCounterTableMerger"));
        }
        this.carriedColumns = Collections.unmodifiableList(copied);
    }

    @Override
    public TableMergeResult merge(ZoneMergeParticipant participant, SqlExecutor sourceDb,
                                  SqlExecutor targetDb, ZoneMergeContext context) {
        ZoneMergePolicy policy = participant.policy();
        if (!policy.isKeyValueMerge()) {
            throw new IllegalStateException("<KvCounterTableMerger> 策略不是键值类：table="
                    + participant.tableName() + " policy=" + policy.name()
                    + "。COPY_* / SETTLE_AND_RESET / KEEP_ORIGINAL_ZONE 要用别的迁移器");
        }
        String table = participant.tableName();
        if (policy == ZoneMergePolicy.MERGE_KV_RESET) {
            int deleted = targetDb.update("DELETE FROM " + table + " WHERE " + zoneIdColumn + " = ?",
                    Integer.valueOf(context.targetUnitId()));
            return new TableMergeResult(table, policy, 0L, deleted,
                    "清空目标单元状态（新周期起点），源侧不搬运；删除 " + deleted + " 行");
        }

        Map<String, Long> targetValues = loadTargetValues(targetDb, table, context.targetUnitId());
        List<SourceRow> sourceRows = loadSourceRows(sourceDb, table);

        List<Object[]> inserts = new ArrayList<Object[]>();
        long written = 0L;
        long kept = 0L;
        for (SourceRow row : sourceRows) {
            Long targetValue = targetValues.get(row.key);
            if (targetValue == null) {
                Object[] args = new Object[3 + row.carried.length];
                args[0] = Integer.valueOf(context.targetUnitId());
                args[1] = row.key;
                args[2] = Long.valueOf(row.value);
                System.arraycopy(row.carried, 0, args, 3, row.carried.length);
                inserts.add(args);
                targetValues.put(row.key, Long.valueOf(row.value));
                continue;
            }
            switch (policy) {
                case MERGE_KV_SUM: {
                    long merged = targetValue.longValue() + row.value;
                    written += updateValue(targetDb, table, merged, context.targetUnitId(), row.key);
                    targetValues.put(row.key, Long.valueOf(merged));
                    break;
                }
                case MERGE_KV_MAX: {
                    if (row.value > targetValue.longValue()) {
                        written += updateValue(targetDb, table, row.value, context.targetUnitId(), row.key);
                        targetValues.put(row.key, Long.valueOf(row.value));
                    } else {
                        kept++;
                    }
                    break;
                }
                case MERGE_KV_KEEP_TARGET: {
                    kept++;
                    break;
                }
                default:
                    throw new IllegalStateException("<KvCounterTableMerger> 未处理的键值策略：" + policy.name()
                            + " table=" + table);
            }
        }
        if (!inserts.isEmpty()) {
            targetDb.batch(ZoneMergeSqls.insertSql(table, insertColumns()), inserts);
            written += inserts.size();
        }
        return new TableMergeResult(table, policy, sourceRows.size(), written,
                "目标已有的键保留 " + kept + " 个，插入 " + inserts.size() + " 个新键");
    }

    private List<String> insertColumns() {
        List<String> columns = new ArrayList<String>(3 + carriedColumns.size());
        columns.add(zoneIdColumn);
        columns.add(keyColumn);
        columns.add(valueColumn);
        columns.addAll(carriedColumns);
        return columns;
    }

    private Map<String, Long> loadTargetValues(SqlExecutor targetDb, String table, int targetUnitId) {
        List<Object[]> rows = targetDb.query(
                "SELECT " + keyColumn + ", " + valueColumn + " FROM " + table
                        + " WHERE " + zoneIdColumn + " = ?",
                rs -> new Object[]{rs.getString(1), Long.valueOf(rs.getLong(2))},
                Integer.valueOf(targetUnitId));
        Map<String, Long> values = new LinkedHashMap<String, Long>();
        for (Object[] row : rows) {
            values.put((String) row[0], (Long) row[1]);
        }
        return values;
    }

    private List<SourceRow> loadSourceRows(SqlExecutor sourceDb, String table) {
        StringBuilder columns = new StringBuilder(keyColumn).append(", ").append(valueColumn);
        for (String carried : carriedColumns) {
            columns.append(", ").append(carried);
        }
        return sourceDb.query("SELECT " + columns + " FROM " + table, rs -> {
            Object[] carried = new Object[carriedColumns.size()];
            for (int i = 0; i < carried.length; i++) {
                carried[i] = rs.getObject(3 + i);
            }
            return new SourceRow(rs.getString(1), rs.getLong(2), carried);
        });
    }

    private long updateValue(SqlExecutor targetDb, String table, long value, int targetUnitId, String key) {
        return targetDb.update("UPDATE " + table + " SET " + valueColumn + " = ? WHERE "
                        + zoneIdColumn + " = ? AND " + keyColumn + " = ?",
                Long.valueOf(value), Integer.valueOf(targetUnitId), key);
    }

    /** 一行源数据（键值表）。 */
    private static final class SourceRow {

        private final String key;

        private final long value;

        private final Object[] carried;

        private SourceRow(String key, long value, Object[] carried) {
            this.key = key;
            this.value = value;
            this.carried = carried;
        }
    }
}
