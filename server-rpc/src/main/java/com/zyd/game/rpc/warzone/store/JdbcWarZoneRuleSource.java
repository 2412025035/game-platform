package com.zyd.game.rpc.warzone.store;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.warzone.RemainderPolicy;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.warzone.ZoneIdRange;
import com.zyd.game.misc.warzone.publish.RuleLookup;
import com.zyd.game.misc.warzone.publish.WarZoneRuleSource;
import com.zyd.game.misc.zone.ZoneStatus;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 用 JDBC 实现的 {@link WarZoneRuleSource}：从 {@code platform_warzone.warzone_rule} +
 * {@code warzone_rule_group} 读「这一期发不发、按什么规则排」。
 *
 * <p><b>定位</b>：内部实现，由发布角色组合根装配；业务侧只认 {@link WarZoneRuleSource} 这个函数式接口。
 *
 * <p><b>三态是本类唯一值得读的地方</b>：{@link RuleLookup} 的三种返回在库里对应三种行状态，
 * 混成两种就会把运营的正常安排当成故障（或反过来把漏配当成「本期不开」）：
 * <ul>
 *   <li>行不存在 → {@link RuleLookup.Missing}（<b>该告警</b>：没人安排这一期）；</li>
 *   <li>{@code RuleType = NOT_SCHEDULED} → {@link RuleLookup.NotScheduled}（<b>不告警</b>：
 *       循环时间类活动、本期停开都是合法安排，见任务书 §8.4 与 2026-11-04 用户口径）；</li>
 *   <li>另外两种 → {@link RuleLookup.Found}。</li>
 * </ul>
 * 用「一行显式登记」而不是「不建行」表达「确定不开」，是因为空白的语义在库里看不出来 ——
 * 区分不出来，就只能二选一：要么漏配时静默、要么停开时误告警。
 *
 * <p><b>配置错误必须响亮失败</b>：{@code RuleType} 拼错、{@code OPEN_TIME_GROUPED} 少填必需列、
 * {@code EXPLICIT} 一行分组都没有 —— 这些都是「人填错了」，返回 {@code Missing} 会让它看起来像
 * 「还没安排」并在下一轮继续安静地不发布。所以这里抛 {@link IllegalStateException} 并带上
 * {@code purpose} / {@code periodKey} / 具体列名，让报错本身能定位到哪一行。
 *
 * <p><b>读不用事务</b>：单条查询，且规则表由人改、不在发布事务里改 ——
 * 读到「改了一半」的窗口只有一种：{@code warzone_rule} 已更新而 {@code warzone_rule_group} 还没写完。
 * 这种情况靠 {@code RuleVersion} 收尾（改分组时必须同时把版本 +1），不是靠事务；
 * 反过来给每次读取包事务会在每轮 tick 上多两个往返，收益为零。
 *
 * <p><b>并发</b>：本类无状态（只持有一个 {@link Jdbc}），可多线程共享。
 */
public final class JdbcWarZoneRuleSource implements WarZoneRuleSource {

    /** 手排：分组由 {@code warzone_rule_group} 给出。 */
    public static final String TYPE_EXPLICIT = "EXPLICIT";

    /** 按开服天数自动分组：参数全在 {@code warzone_rule} 这一行里。 */
    public static final String TYPE_OPEN_TIME_GROUPED = "OPEN_TIME_GROUPED";

    /** 按 zoneId 区间分组：区间在 {@code warzone_rule.RangeConfig}（{@code min-max,min-max}）。 */
    public static final String TYPE_ZONE_RANGE_GROUPED = "ZONE_RANGE_GROUPED";

    /** 全服唯一逻辑域（组号恒 0）。 */
    public static final String TYPE_SINGLETON_GLOBAL = "SINGLETON_GLOBAL";

    /** 本期明确不开（合法情况，不告警）。 */
    public static final String TYPE_NOT_SCHEDULED = "NOT_SCHEDULED";

    private static final String SQL_RULE =
            "SELECT RuleType, RuleVersion, GroupSize, MinOpenDays, RemainderPolicy, IncludedStatuses, RangeConfig, "
                    + "AllowMergeUnitSplit, Note FROM warzone_rule WHERE Purpose = ? AND PeriodKey = ?";

    private static final String SQL_GROUPS =
            "SELECT GroupIndex, ZoneId FROM warzone_rule_group "
                    + "WHERE Purpose = ? AND PeriodKey = ? ORDER BY GroupIndex, Position";

    private final Jdbc jdbc;

    public JdbcWarZoneRuleSource(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource");
        this.jdbc = new Jdbc(dataSource);
    }

    @Override
    public RuleLookup ruleFor(String purpose, String periodKey) {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(periodKey, "periodKey");
        Optional<RuleRow> found = jdbc.queryOne(SQL_RULE, JdbcWarZoneRuleSource::mapRow, purpose, periodKey);
        if (found.isEmpty()) {
            return RuleLookup.missing("warzone_rule 里没有 Purpose=" + purpose + " PeriodKey=" + periodKey
                    + " —— 没登记不等于「确定不开」，本期不开请显式写一行 RuleType=" + TYPE_NOT_SCHEDULED);
        }
        RuleRow row = found.get();
        String where = "Purpose=" + purpose + " PeriodKey=" + periodKey;
        switch (row.type()) {
            case TYPE_NOT_SCHEDULED:
                return RuleLookup.notScheduled(noteOr(row.note(), "未填 Note"));
            case TYPE_EXPLICIT:
                return RuleLookup.found(new WarZoneRule.ExplicitList(
                        purpose, periodKey, row.ruleVersion(), row.allowMergeUnitSplit(),
                        loadGroups(purpose, periodKey)));
            case TYPE_OPEN_TIME_GROUPED:
                return RuleLookup.found(openTimeGrouped(purpose, periodKey, row, where));
            case TYPE_ZONE_RANGE_GROUPED:
                return RuleLookup.found(zoneRangeGrouped(purpose, periodKey, row, where));
            case TYPE_SINGLETON_GLOBAL:
                return RuleLookup.found(new WarZoneRule.SingletonGlobal(purpose, periodKey, row.ruleVersion(),
                        parseStatuses(row.includedStatuses(), where), false));
            default:
                throw new IllegalStateException("warzone_rule.RuleType 不认识：" + row.type() + "（" + where
                        + "）；合法值只有 " + TYPE_EXPLICIT + " / " + TYPE_OPEN_TIME_GROUPED + " / "
                        + TYPE_ZONE_RANGE_GROUPED + " / " + TYPE_SINGLETON_GLOBAL + " / " + TYPE_NOT_SCHEDULED);
        }
    }

    /**
     * 区间规则：{@code RangeConfig} 是 {@code min-max,min-max}（闭区间、顺序即组号）。
     *
     * <p>格式错误必须抛：把一段看不懂的区间当成空列表，会让这一期变成「一个服都没有的划分」，
     * 而那种划分在发布侧看起来完全合法。
     */
    private WarZoneRule zoneRangeGrouped(String purpose, String periodKey, RuleRow row, String where) {
        String raw = row.rangeConfig();
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException("warzone_rule.RangeConfig 为空（" + where + "，RuleType="
                    + TYPE_ZONE_RANGE_GROUPED + "）；格式是 min-max,min-max（闭区间，顺序即组号）");
        }
        List<ZoneIdRange> ranges = new ArrayList<>();
        for (String segment : raw.split(",")) {
            String text = segment.trim();
            if (text.isEmpty()) {
                continue;
            }
            int dash = text.indexOf('-');
            if (dash <= 0 || dash == text.length() - 1) {
                throw new IllegalStateException("warzone_rule.RangeConfig 段格式应为 min-max：「" + text
                        + "」（" + where + "）");
            }
            try {
                ranges.add(new ZoneIdRange(Integer.parseInt(text.substring(0, dash).trim()),
                        Integer.parseInt(text.substring(dash + 1).trim())));
            } catch (NumberFormatException e) {
                throw new IllegalStateException("warzone_rule.RangeConfig 段里的数字不是整数：「" + text
                        + "」（" + where + "）", e);
            }
        }
        if (ranges.isEmpty()) {
            throw new IllegalStateException("warzone_rule.RangeConfig 解析后一个区间都没有（" + where + "）");
        }
        Set<ZoneStatus> statuses = parseStatuses(row.includedStatuses(), where);
        int minOpenDays = row.minOpenDays() == null ? 0 : row.minOpenDays();
        return new WarZoneRule.ZoneRangeGrouped(purpose, periodKey, row.ruleVersion(), ranges, minOpenDays, statuses,
                row.allowMergeUnitSplit());
    }

    private WarZoneRule openTimeGrouped(String purpose, String periodKey, RuleRow row, String where) {
        if (row.groupSize() == null) {
            throw new IllegalStateException("warzone_rule.GroupSize 为空（" + where + "，RuleType="
                    + TYPE_OPEN_TIME_GROUPED + "）");
        }
        if (row.minOpenDays() == null) {
            throw new IllegalStateException("warzone_rule.MinOpenDays 为空（" + where + "，RuleType="
                    + TYPE_OPEN_TIME_GROUPED + "）");
        }
        if (row.remainderPolicy() == null) {
            throw new IllegalStateException("warzone_rule.RemainderPolicy 为空（" + where + "，RuleType="
                    + TYPE_OPEN_TIME_GROUPED + "）；" + RemainderPolicy.REJECT + " / " + RemainderPolicy.ACCEPT
                    + " / " + RemainderPolicy.DROP + " 语义不同，不能替你选");
        }
        Set<ZoneStatus> statuses = parseStatuses(row.includedStatuses(), where);
        return new WarZoneRule.OpenTimeGrouped(purpose, periodKey, row.ruleVersion(), row.groupSize(),
                row.minOpenDays(), RemainderPolicy.valueOf(row.remainderPolicy().trim()), statuses);
    }

    private static Set<ZoneStatus> parseStatuses(String raw, String where) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException("warzone_rule.IncludedStatuses 为空（" + where + "）；"
                    + "「一个服都不选」应当用 RuleType=" + TYPE_NOT_SCHEDULED + " 表达，不要留空");
        }
        Set<ZoneStatus> statuses = EnumSet.noneOf(ZoneStatus.class);
        for (String token : raw.split(",")) {
            String name = token.trim();
            if (name.isEmpty()) {
                continue;
            }
            try {
                statuses.add(ZoneStatus.valueOf(name));
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("warzone_rule.IncludedStatuses 里有不认识的状态：" + name
                        + "（" + where + "）；合法值是 " + EnumSet.allOf(ZoneStatus.class), e);
            }
        }
        if (statuses.isEmpty()) {
            throw new IllegalStateException("warzone_rule.IncludedStatuses 解析后一个状态都没有（" + where + "）");
        }
        return statuses;
    }

    private List<List<Integer>> loadGroups(String purpose, String periodKey) {
        List<GroupRow> rows = jdbc.query(SQL_GROUPS,
                rs -> new GroupRow(rs.getInt("GroupIndex"), rs.getInt("ZoneId")), purpose, periodKey);
        if (rows.isEmpty()) {
            throw new IllegalStateException("warzone_rule.RuleType=" + TYPE_EXPLICIT
                    + " 但 warzone_rule_group 一行都没有（Purpose=" + purpose + " PeriodKey=" + periodKey
                    + "）；手排漏填会让这一期发布成空划分");
        }
        List<List<Integer>> groups = new ArrayList<>();
        int currentIndex = Integer.MIN_VALUE;
        for (GroupRow row : rows) {
            if (row.groupIndex() != currentIndex) {
                groups.add(new ArrayList<>());
                currentIndex = row.groupIndex();
            }
            groups.get(groups.size() - 1).add(row.zoneId());
        }
        return groups;
    }

    private static String noteOr(String note, String fallback) {
        return note == null || note.isBlank() ? fallback : note;
    }

    private static RuleRow mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new RuleRow(
                rs.getString("RuleType"),
                rs.getLong("RuleVersion"),
                integerOrNull(rs, "GroupSize"),
                integerOrNull(rs, "MinOpenDays"),
                rs.getString("RemainderPolicy"),
                rs.getString("IncludedStatuses"),
                rs.getString("RangeConfig"),
                rs.getBoolean("AllowMergeUnitSplit"),
                rs.getString("Note"));
    }

    private static Integer integerOrNull(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : Integer.valueOf(value);
    }

    private record RuleRow(String type, long ruleVersion, Integer groupSize, Integer minOpenDays,
                           String remainderPolicy, String includedStatuses, String rangeConfig,
                           boolean allowMergeUnitSplit, String note) {
    }

    private record GroupRow(int groupIndex, int zoneId) {
    }
}
