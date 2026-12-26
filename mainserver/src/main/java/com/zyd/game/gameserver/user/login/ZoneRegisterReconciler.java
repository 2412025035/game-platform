package com.zyd.game.gameserver.user.login;

import com.zyd.game.jdbc.RowMapper;
import com.zyd.game.jdbc.SqlExecutor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * <b>注册人数上限的对账 / 修复</b>（资源库 {@code zone_register_counter} /
 * {@code zone_register_reservation} / {@code zonemergerecord} / {@code zoneconfig}）。
 *
 * <h2>修复范围（只允许安全的单调修正）</h2>
 * <ol>
 *   <li><b>合服累加</b>：按 {@code zonemergerecord} 升序，把 {@code FromZoneRIds} 各老单元的
 *       {@code RegisterCount} 并入 {@code ToZoneRId}，再把老单元行清零/删除。单条自连接
 *       {@code UPDATE} 同时完成「加目标 + 清来源」，重复执行不会重复累加（死字段被清零）。</li>
 *   <li><b>欠账补齐</b>：某单元 {@code RegisterCount} 小于「该单元（含并进来的老单元）
 *       已计数预留（{@code State IN (1,2)}）行数」时上调到该下界；<b>只上调、不下调</b>——
 *       删除角色不释放名额，当前可见行数只会小于历史累计值，不能据此减计数。</li>
 *   <li><b>超时 PENDING 清理</b>：{@code State=0}（尚未计数）且早于阈值的预留行直接删除；
 *       不影响名额。{@code State=1}（已计数未确认）只报告、<b>不自动改动</b>：
 *       它已经占着名额，同账号重试超时后可接管且不重复计数，删掉反而可能释放不该释放的名额。</li>
 * </ol>
 *
 * <h2>只读报告</h2>
 * <ul>
 *   <li>启用上限的区服中，按权威计数已达到上限的（与 {@code /zones} 的 FULL 展示对应）；</li>
 *   <li>{@code zoneconfig.CurRegisterCount} 与权威计数的差异（仅告警，<b>不回写</b>：
 *       该列不是事实源，避免形成双写）；</li>
 *   <li>不属于任何现有合服单元、也不在任何合服记录里的非零计数行（孤立行，只告警）。</li>
 * </ul>
 *
 * <p><b>并发</b>：只持有线程安全的 {@link SqlExecutor} 与时钟；默认按只读 dry-run 运行，
 * 只有显式 {@code apply=true} 才写库。合服/修复应在合服窗口或停服维护时执行。
 */
public final class ZoneRegisterReconciler {

    /**
     * 默认把超过 10 分钟仍停留在 PENDING（未计数）的预留视为可清理残留。
     */
    public static final long DEFAULT_STALE_RESERVATION_MS = 10 * 60 * 1000L;

    public static final String KIND_MERGE = "merge";
    public static final String KIND_UNDERCOUNT = "undercount";

    private static final String SQL_COUNTERS =
            "SELECT ZoneUnitId, RegisterCount FROM zone_register_counter";

    private static final String SQL_MERGES =
            "SELECT TaskIdentifier, FromZoneRIds, ToZoneRId FROM zonemergerecord "
                    + "ORDER BY RecordDateTime ASC";

    private static final String SQL_RESERVATIONS =
            "SELECT ZoneUnitId, State, COUNT(*) FROM zone_register_reservation "
                    + "GROUP BY ZoneUnitId, State";

    private static final String SQL_STALE_PENDING =
            "SELECT COUNT(*) FROM zone_register_reservation WHERE State = 0 AND ReservedAtMs < ?";

    private static final String SQL_STALE_RESERVED =
            "SELECT COUNT(*) FROM zone_register_reservation WHERE State = 1 AND ReservedAtMs < ?";

    private static final String SQL_ZONES =
            "SELECT ZoneId, ZoneUnitId, EnableLimitRegister, MaxRegisterCount, CurRegisterCount "
                    + "FROM zoneconfig";

    private static final String SQL_UNITS = "SELECT ZoneUnitId FROM zoneunit";

    private static final String SQL_ENSURE_COUNTER =
            "INSERT IGNORE INTO zone_register_counter(ZoneUnitId, RegisterCount, UpdatedAtMs) "
                    + "VALUES (?, 0, ?)";

    /**
     * 单条自连接更新：把来源单元的累计数并入目标单元并同时清零来源。
     * InnoDB 下一条语句原子完成，崩溃/重跑都不会重复累加（来源已为 0）。
     */
    private static final String SQL_FOLD_COUNTER =
            "UPDATE zone_register_counter t JOIN zone_register_counter f ON f.ZoneUnitId = ? "
                    + "SET t.RegisterCount = t.RegisterCount + f.RegisterCount, t.UpdatedAtMs = ?, "
                    + "f.RegisterCount = 0, f.UpdatedAtMs = ? "
                    + "WHERE t.ZoneUnitId = ? AND f.RegisterCount > 0";

    private static final String SQL_DELETE_ZERO_COUNTER =
            "DELETE FROM zone_register_counter WHERE ZoneUnitId = ? AND RegisterCount = 0";

    private static final String SQL_RAISE_COUNTER =
            "UPDATE zone_register_counter SET RegisterCount = ?, UpdatedAtMs = ? "
                    + "WHERE ZoneUnitId = ? AND RegisterCount < ?";

    private static final String SQL_DELETE_STALE_PENDING =
            "DELETE FROM zone_register_reservation WHERE State = 0 AND ReservedAtMs < ?";

    private final SqlExecutor executor;
    private final LongSupplier clock;
    private final long staleReservationMs;

    public ZoneRegisterReconciler(SqlExecutor executor) {
        this(executor, System::currentTimeMillis, DEFAULT_STALE_RESERVATION_MS);
    }

    public ZoneRegisterReconciler(SqlExecutor executor, LongSupplier clock) {
        this(executor, clock, DEFAULT_STALE_RESERVATION_MS);
    }

    public ZoneRegisterReconciler(SqlExecutor executor, LongSupplier clock, long staleReservationMs) {
        this.executor = Objects.requireNonNull(executor, "executor 不能为 null");
        this.clock = Objects.requireNonNull(clock, "clock 不能为 null");
        if (staleReservationMs <= 0) {
            throw new IllegalArgumentException("staleReservationMs 必须为正：" + staleReservationMs);
        }
        this.staleReservationMs = staleReservationMs;
    }

    /**
     * 沿合服链解析到最终有效单元；带环路保护（脏配置时停在当前值）。
     */
    static int resolveUnit(int unitId, Map<Integer, Integer> redirect) {
        int current = unitId;
        int guard = redirect.size() + 1;
        while (guard-- > 0) {
            Integer next = redirect.get(Integer.valueOf(current));
            if (next == null || next.intValue() == current) {
                break;
            }
            current = next.intValue();
        }
        return current;
    }

    /**
     * 与 {@code ZoneLoader.splitToIntList} 相同口径：逗号分隔，空/非法项跳过。
     */
    static List<Integer> parseIds(String text) {
        if (text == null || text.isBlank()) {
            return Collections.emptyList();
        }
        List<Integer> result = new ArrayList<>();
        for (String part : text.split(",")) {
            try {
                result.add(Integer.valueOf(part.trim()));
            } catch (NumberFormatException ignored) {
                // 运维手填的脏段跳过，不让整份对账失败
            }
        }
        return result;
    }

    /**
     * 执行一次对账。
     *
     * @param apply {@code false} 只计算并返回差异（dry-run）；{@code true} 按计划执行安全修复
     */
    public Report reconcile(boolean apply) {
        long nowMs = clock.getAsLong();
        long staleBeforeMs = nowMs - staleReservationMs;

        Map<Integer, Long> counters = loadCounters();
        List<MergeRow> merges = loadMerges();
        Map<Integer, long[]> reservations = loadReservations();
        Map<Integer, ZoneRow> zones = loadZones();
        Set<Integer> knownUnits = loadUnits();

        Map<Integer, Long> projected = new LinkedHashMap<>(counters);
        Map<Integer, Integer> redirect = new LinkedHashMap<>();
        List<Diff> diffs = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        // 1. 合服累加：按记录时间升序模拟，from 单元的累计数并入 to 单元（多级合服逐级传递）。
        Set<Integer> mergeReferencedUnits = new LinkedHashSet<>();
        for (MergeRow merge : merges) {
            mergeReferencedUnits.add(Integer.valueOf(merge.toUnitId()));
            for (int from : merge.fromUnitIds()) {
                mergeReferencedUnits.add(Integer.valueOf(from));
                if (from == merge.toUnitId()) {
                    continue;
                }
                redirect.put(Integer.valueOf(from), Integer.valueOf(merge.toUnitId()));
                long amount = projected.getOrDefault(Integer.valueOf(from), 0L);
                if (amount > 0) {
                    diffs.add(new Diff(KIND_MERGE, from, merge.toUnitId(), amount, 0L,
                            "合服记录 " + merge.taskIdentifier() + "：并入目标单元"));
                    projected.put(Integer.valueOf(from), 0L);
                    projected.merge(Integer.valueOf(merge.toUnitId()), amount, Long::sum);
                }
            }
        }

        // 2. 欠账补齐：有效单元的历史累计数不得小于已计数预留（RESERVED/CONFIRMED）行数。
        Map<Integer, Long> countedReservations = new LinkedHashMap<>();
        for (Map.Entry<Integer, long[]> entry : reservations.entrySet()) {
            int effective = resolveUnit(entry.getKey().intValue(), redirect);
            long[] byState = entry.getValue();
            long counted = byState[1] + byState[2];
            if (counted > 0) {
                countedReservations.merge(Integer.valueOf(effective), counted, Long::sum);
            }
        }
        for (Map.Entry<Integer, Long> entry : countedReservations.entrySet()) {
            int unit = entry.getKey().intValue();
            long lowerBound = entry.getValue().longValue();
            long current = projected.getOrDefault(Integer.valueOf(unit), 0L);
            if (current < lowerBound) {
                diffs.add(new Diff(KIND_UNDERCOUNT, unit, unit, current, lowerBound,
                        "累计数低于已计数预留（RESERVED+CONFIRMED）下界，只上调不下调"));
                projected.put(Integer.valueOf(unit), lowerBound);
            }
        }

        // 3. 超时残留预留。
        long stalePending = scalarLong(SQL_STALE_PENDING, staleBeforeMs);
        long staleReserved = scalarLong(SQL_STALE_RESERVED, staleBeforeMs);
        if (staleReserved > 0) {
            warnings.add("存在 " + staleReserved + " 条超时未确认的 RESERVED 预留：已计入名额，"
                    + "同账号重试可接管且不重复计数；不自动删除/改状态");
        }

        // 4. 只读展示与告警。
        List<String> fullZones = new ArrayList<>();
        for (ZoneRow zone : zones.values()) {
            int effectiveUnit = resolveUnit(zone.zoneUnitId(), redirect);
            long count = projected.getOrDefault(Integer.valueOf(effectiveUnit), 0L);
            if (zone.enableLimitRegister() && zone.maxRegisterCount() > 0) {
                if (count >= zone.maxRegisterCount()) {
                    fullZones.add("zoneId=" + zone.zoneId() + " zoneUnitId=" + zone.zoneUnitId()
                            + " registerCount=" + count + " maxRegisterCount=" + zone.maxRegisterCount());
                }
                if (zone.curRegisterCount() != count) {
                    notes.add("zoneId=" + zone.zoneId() + " zoneconfig.CurRegisterCount="
                            + zone.curRegisterCount() + " 与权威计数 " + count
                            + " 不一致（只读提示，不回写该列）");
                }
            }
        }
        for (Map.Entry<Integer, Long> entry : counters.entrySet()) {
            int unit = entry.getKey().intValue();
            if (entry.getValue().longValue() > 0 && !knownUnits.contains(Integer.valueOf(unit))
                    && !mergeReferencedUnits.contains(Integer.valueOf(unit))) {
                warnings.add("孤立的计数行：unit=" + unit + " registerCount=" + entry.getValue()
                        + "（不在 zoneunit，也不在合服记录里；不自动删除）");
            }
        }

        Report report = new Report(false, diffs, fullZones, notes, warnings, stalePending, 0L,
                staleReserved);
        if (!apply) {
            return report;
        }
        applyDiffs(diffs, nowMs);
        long deleted = stalePending == 0 ? 0L : executor.update(SQL_DELETE_STALE_PENDING, staleBeforeMs);
        return new Report(true, diffs, fullZones, notes, warnings, stalePending, deleted,
                staleReserved);
    }

    private void applyDiffs(List<Diff> diffs, long nowMs) {
        for (Diff diff : diffs) {
            if (KIND_MERGE.equals(diff.kind())) {
                executor.update(SQL_ENSURE_COUNTER, diff.targetUnitId(), nowMs);
                executor.update(SQL_FOLD_COUNTER, diff.sourceUnitId(), nowMs, nowMs,
                        diff.targetUnitId());
                executor.update(SQL_DELETE_ZERO_COUNTER, diff.sourceUnitId());
            } else if (KIND_UNDERCOUNT.equals(diff.kind())) {
                executor.update(SQL_ENSURE_COUNTER, diff.targetUnitId(), nowMs);
                executor.update(SQL_RAISE_COUNTER, diff.after(), nowMs, diff.targetUnitId(),
                        diff.after());
            } else {
                throw new IllegalStateException("未知的对账差异类型：" + diff.kind());
            }
        }
    }

    private Map<Integer, Long> loadCounters() {
        Map<Integer, Long> result = new LinkedHashMap<>();
        for (Map.Entry<Integer, Long> row : executor.query(SQL_COUNTERS,
                (RowMapper<Map.Entry<Integer, Long>>) rs ->
                        Map.entry(Integer.valueOf(rs.getInt(1)), Long.valueOf(rs.getLong(2))))) {
            result.put(row.getKey(), row.getValue());
        }
        return result;
    }

    private List<MergeRow> loadMerges() {
        List<MergeRow> result = new ArrayList<>();
        for (MergeRow row : executor.query(SQL_MERGES, (RowMapper<MergeRow>) rs ->
                new MergeRow(rs.getString(1), parseIds(rs.getString(2)), rs.getInt(3)))) {
            result.add(row);
        }
        return result;
    }

    private Map<Integer, long[]> loadReservations() {
        Map<Integer, long[]> result = new LinkedHashMap<>();
        List<ReservationAgg> rows = executor.query(SQL_RESERVATIONS,
                (RowMapper<ReservationAgg>) rs ->
                        new ReservationAgg(rs.getInt(1), rs.getInt(2), rs.getLong(3)));
        for (ReservationAgg row : rows) {
            long[] counts = result.computeIfAbsent(Integer.valueOf(row.unitId()), key -> new long[3]);
            if (row.state() >= 0 && row.state() < counts.length) {
                counts[row.state()] += row.count();
            }
        }
        return result;
    }

    private Map<Integer, ZoneRow> loadZones() {
        Map<Integer, ZoneRow> result = new LinkedHashMap<>();
        for (ZoneRow row : executor.query(SQL_ZONES, (RowMapper<ZoneRow>) rs ->
                new ZoneRow(rs.getInt(1), rs.getInt(2), rs.getInt(3) != 0, rs.getInt(4),
                        rs.getLong(5)))) {
            result.put(Integer.valueOf(row.zoneId()), row);
        }
        return result;
    }

    private Set<Integer> loadUnits() {
        Set<Integer> result = new LinkedHashSet<>();
        for (Integer unit : executor.query(SQL_UNITS,
                (RowMapper<Integer>) rs -> Integer.valueOf(rs.getInt(1)))) {
            result.add(unit);
        }
        return result;
    }

    private long scalarLong(String sql, Object... args) {
        return executor.queryLong(sql, args).orElse(0L);
    }

    /**
     * 对账计划里的一条差异。
     */
    public record Diff(String kind, int sourceUnitId, int targetUnitId, long before, long after,
                       String detail) {
    }

    /**
     * 一次对账（dry-run 或已执行修复）的完整结果。
     */
    public record Report(boolean applied, List<Diff> diffs, List<String> fullZones, List<String> notes,
                         List<String> warnings, long stalePending, long stalePendingDeleted,
                         long staleReserved) {

        public Report {
            diffs = List.copyOf(diffs);
            fullZones = List.copyOf(fullZones);
            notes = List.copyOf(notes);
            warnings = List.copyOf(warnings);
        }

        /**
         * 是否存在需要修复的动作（不含只读报告）。
         */
        public boolean hasActions() {
            return !diffs.isEmpty() || stalePending > 0;
        }

        /**
         * 面向运维/审计的纯文本报告（一行一条，便于落盘对比）。
         */
        public String toText() {
            StringBuilder out = new StringBuilder();
            out.append("mode=").append(applied ? "APPLY" : "DRY-RUN").append('\n');
            for (Diff d : diffs) {
                if (KIND_MERGE.equals(d.kind())) {
                    out.append("[merge] unit=").append(d.sourceUnitId()).append(" -> unit=")
                            .append(d.targetUnitId()).append(" registerCount=").append(d.before())
                            .append("（").append(d.detail()).append("）\n");
                } else if (KIND_UNDERCOUNT.equals(d.kind())) {
                    out.append("[undercount] unit=").append(d.targetUnitId()).append(" count ")
                            .append(d.before()).append(" -> ").append(d.after())
                            .append("（").append(d.detail()).append("）\n");
                } else {
                    out.append('[').append(d.kind()).append("] unit=").append(d.sourceUnitId())
                            .append(" -> unit=").append(d.targetUnitId()).append(" before=")
                            .append(d.before()).append(" after=").append(d.after())
                            .append("（").append(d.detail()).append("）\n");
                }
            }
            for (String full : fullZones) {
                out.append("[full] ").append(full).append('\n');
            }
            for (String note : notes) {
                out.append("[note] ").append(note).append('\n');
            }
            for (String warning : warnings) {
                out.append("[warn] ").append(warning).append('\n');
            }
            out.append("stalePending=").append(stalePending)
                    .append(" stalePendingDeleted=").append(stalePendingDeleted)
                    .append(" staleReserved=").append(staleReserved).append('\n');
            return out.toString();
        }
    }

    private record MergeRow(String taskIdentifier, List<Integer> fromUnitIds, int toUnitId) {
    }

    private record ReservationAgg(int unitId, int state, long count) {
    }

    private record ZoneRow(int zoneId, int zoneUnitId, boolean enableLimitRegister,
                           int maxRegisterCount, long curRegisterCount) {
    }
}
