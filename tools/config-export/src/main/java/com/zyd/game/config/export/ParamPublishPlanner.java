package com.zyd.game.config.export;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * <b>把「本次参数快照」变成「一条只写 base 的 SQL + 一份遮蔽报告」</b>。
 *
 * <p><b>定位</b>：导出侧的落库生成器（{@code config-strategy.md} §10：生成增量 SQL，不直连库）。
 * 它不连接任何数据库，输出的是可 diff、可 review、可回滚的脚本。
 *
 * <h2>三条不可动摇的边界</h2>
 * <ul>
 * <li><b>只写 {@code config_param}</b>：本类没有任何一条代码路径生成 {@code config_override} 的
 * 写入语句。这不是「暂时没写」，而是分工 —— GM 覆盖只有一个写者（GM 自己），
 * 导出流程碰它就等于出现两个写者，而两个写者的表现是「我导了库怎么没生效」。
 * 用例 {@code ParamPublishPlannerTest} 直接断言生成的 SQL 里不出现这张表名。</li>
 * <li><b>只输出变化行</b>：与上一次快照逐键比较，值相同就不写。整批全量重写会让每次发布都
 * 改所有行的 {@code UpdatedAtMs}，之后没人能从这张表看出「这次到底改了什么」。</li>
 * <li><b>遮蔽必须报告</b>：本次改动的键若正被 GM 覆盖，新 base 写进去也<b>不会立刻生效</b>。
 * 报告缺这一行，「导了没生效」必然发生一次（{@code config-strategy.md} §9.2 第 4 条）。</li>
 * </ul>
 *
 * <h2>为什么不用「按行自增的版本号」</h2>
 * {@code Version} 是<b>批次号</b>：同一次导出写进去的行必须是同一个数，否则「这一批改了哪些键」
 * 就无法用一条 SQL 查出来。批次号由调用方给（{@code --version}），本类只校验它 {@code >= 1}。
 *
 * <h2>已知边界</h2>
 * <ul>
 * <li><b>不生成 DELETE</b>：键从表里消失时库里那行留着（理由见 {@link ParamPublishPlan}）。</li>
 * <li><b>转义按 MySQL 默认模式</b>（反斜杠是转义符）：值里的 {@code \} 与 {@code '} 都会被转义；
 * 若目标库开了 {@code NO_BACKSLASH_ESCAPES}，反斜杠会被多转义一层，那时要改这里而不是改数据。</li>
 * <li><b>一条 INSERT 装整批变化</b>：单条语句天然原子，不必为「行数多」拆批 —— 运营参数是
 * 几十到几百条的量级，拆批只会多出「一半提交」的中间状态。</li>
 * </ul>
 *
 * <p><b>并发</b>：无可变状态，静态方法，可并发调用。
 */
public final class ParamPublishPlanner {

    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private ParamPublishPlanner() {
    }

    /**
     * 生成一次导出的 SQL 与遮蔽报告。
     *
     * @param env      环境（dev/test/prod）；同一批必须同一个环境
     * @param version  导出批次号（{@code >= 1}）
     * @param nowMs    生成时刻（epoch 毫秒），写进 {@code UpdatedAtMs} 与遮蔽报告的到期时间
     * @param zone     报告里时间的人读时区（脚本要可复现，所以由调用方给，不读系统默认）
     * @param current  本次参数快照
     * @param previous 上一次导出写进库的快照；空列表表示「库里还没有任何 base」（全部算新增）
     * @param overrides GM 覆盖快照；空列表表示「没有任何覆盖」，报告里会写明这一前提
     * @return SQL 与计数；无变化时 {@link ParamPublishPlan#sql()} 是空串
     * @throws IllegalArgumentException 参数不合法，或输入自相矛盾（同一键重复、同一键两条生效覆盖）
     */
    public static ParamPublishPlan plan(
            String env,
            long version,
            long nowMs,
            ZoneId zone,
            List<ParamRow> current,
            List<ParamRow> previous,
            List<ParamOverride> overrides) {

        if (env == null || !env.matches("[A-Za-z0-9_]{1,16}")) {
            throw new IllegalArgumentException("环境名不合法（只允许字母数字与 _，1~16）：「" + env + "」");
        }
        if (version < 1) {
            throw new IllegalArgumentException("导出批次号必须 >= 1（0 表示「从未发布」，不是批次号）：" + version);
        }
        if (zone == null) {
            throw new IllegalArgumentException("zone 不能是 null（报告要可复现，时区必须显式给）");
        }

        Map<String, String> prev = indexPrevious(previous);
        Map<String, ParamOverride> active = indexActiveOverrides(overrides, nowMs);

        // 排序后生成：两次导出同一份数据必须给出逐字节相同的 SQL，
        // 否则 diff 里全是顺序噪声，评审看不出真正的变化。
        Map<String, ParamRow> ordered = new TreeMap<>();
        for (ParamRow row : current) {
            ParamRow dup = ordered.put(row.id(), row);
            if (dup != null) {
                throw new IllegalArgumentException(
                        "参数快照里同一键出现了两次：" + row.id() + "（值 " + dup.value() + " / " + row.value()
                                + "）；「后一个覆盖前一个」会让同一份文件导出两次结果不同");
            }
        }

        List<ParamRow> changed = new ArrayList<>();
        int unchanged = 0;
        int inserted = 0;
        int updated = 0;
        for (ParamRow row : ordered.values()) {
            String old = prev.get(row.id());
            if (old != null && old.equals(row.value())) {
                unchanged++;
                continue;
            }
            changed.add(row);
            if (old == null) {
                inserted++;
            } else {
                updated++;
            }
        }

        List<String> masked = new ArrayList<>();
        for (ParamRow row : changed) {
            ParamOverride override = active.get(row.id());
            if (override != null) {
                masked.add(maskedLine(row, prev.get(row.id()), override, zone));
            }
        }

        String sql = changed.isEmpty()
                ? ""
                : renderSql(env, version, nowMs, zone, changed, inserted, updated, unchanged, masked);
        return new ParamPublishPlan(sql, inserted, updated, unchanged, masked);
    }

    private static Map<String, String> indexPrevious(List<ParamRow> previous) {
        Map<String, String> prev = new HashMap<>();
        for (ParamRow row : previous) {
            prev.put(row.id(), row.value());
        }
        return prev;
    }

    private static Map<String, ParamOverride> indexActiveOverrides(List<ParamOverride> overrides, long nowMs) {
        Map<String, ParamOverride> active = new HashMap<>();
        for (ParamOverride override : overrides) {
            // 过期覆盖不参与遮蔽判定（判据用 ExpireAtMs，不看库里的 IsActive ——
            // 清理任务漏跑时，按 IsActive 判定会把过期覆盖当成生效，遮蔽报告就会说谎）。
            if (!override.isActiveAt(nowMs)) {
                continue;
            }
            ParamOverride clash = active.put(override.id(), override);
            if (clash != null) {
                // 库里同一键同时有两条生效覆盖，说明 GM 写入路径漏了「先把旧的置 0」。
                // 这里必须失败：随便挑一条会让遮蔽报告给出「看起来正常」的错误结论。
                throw new IllegalArgumentException(
                        "同一键有两条生效覆盖：" + override.id() + "（操作员 " + clash.operator()
                                + " 与 " + override.operator() + "）；"
                                + "GM 写入路径应先撤销旧的，再用 db/schema/11-platform_config.schema.sql 末尾的校验 SQL 复查");
            }
        }
        return active;
    }

    private static String maskedLine(ParamRow row, String oldValue, ParamOverride override, ZoneId zone) {
        String base = oldValue == null ? "(无)" : oldValue;
        return row.id()
                + "  base=" + base + " → " + row.value()
                + "   被 override 遮蔽（" + override.operator()
                + "，override=" + override.value()
                + "，到期 " + format(override.expireAtMs(), zone) + "）";
    }

    private static String renderSql(
            String env,
            long version,
            long nowMs,
            ZoneId zone,
            List<ParamRow> changed,
            int inserted,
            int updated,
            int unchanged,
            List<String> masked) {

        StringBuilder sql = new StringBuilder(256 + changed.size() * 96);
        sql.append("-- 运营参数 base（导出批次 ").append(version)
                .append("，环境 ").append(env)
                .append("，生成于 ").append(format(nowMs, zone)).append("）\n");
        sql.append("-- 只写 config_param：config_override 由 GM 独占写，本脚本一行都没有。\n");
        sql.append("-- 变化 ").append(inserted + updated).append(" 条（新增 ").append(inserted)
                .append(" / 修改 ").append(updated).append("），未变 ").append(unchanged).append(" 条。\n");
        if (masked.isEmpty()) {
            sql.append("-- 没有被 GM 覆盖遮蔽的键（前提：覆盖快照为空，或本次改动的键都没被覆盖）。\n");
        } else {
            sql.append("-- 其中 ").append(masked.size())
                    .append(" 个键当前被 GM 覆盖遮蔽（写进去也不会立刻生效）：\n");
            for (String line : masked) {
                sql.append("--   ").append(line).append('\n');
            }
        }
        sql.append("START TRANSACTION;\n");
        sql.append("INSERT INTO `config_param` "
                + "(`Env`, `TableName`, `ParamKey`, `ParamValue`, `Version`, `UpdatedAtMs`) VALUES\n");
        for (int i = 0; i < changed.size(); i++) {
            ParamRow row = changed.get(i);
            sql.append("  (").append(literal(env)).append(", ")
                    .append(literal(row.table())).append(", ")
                    .append(literal(row.key())).append(", ")
                    .append(literal(row.value())).append(", ")
                    .append(version).append(", ")
                    .append(nowMs).append(')');
            sql.append(i + 1 == changed.size() ? "\n" : ",\n");
        }
        sql.append("ON DUPLICATE KEY UPDATE\n")
                .append("  `ParamValue` = VALUES(`ParamValue`),\n")
                .append("  `Version` = VALUES(`Version`),\n")
                .append("  `UpdatedAtMs` = VALUES(`UpdatedAtMs`);\n");
        sql.append("COMMIT;\n");
        return sql.toString();
    }

    /**
     * 把一个字符串变成 MySQL 的字符串字面量。
     *
     * <p>先转义反斜杠再转义引号：顺序反过来会把「转义引号产生的反斜杠」再转义一次，
     * 值里就会多出反斜杠 —— 那种错误在数据里看不出来，只会在读取时表现为「值不对」。
     */
    static String literal(String value) {
        StringBuilder out = new StringBuilder(value.length() + 2);
        out.append('\'');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '\'' -> out.append("''");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                default -> out.append(c);
            }
        }
        out.append('\'');
        return out.toString();
    }

    private static String format(long epochMs, ZoneId zone) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), zone).format(MINUTE);
    }
}
