package com.zyd.game.gameserver.zone.merge;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>合服迁移器</b>：把源单元 {@code zone_u<from>} 的服共有表搬到目标单元 {@code zone_u<to>}。
 *
 * <h2>执行顺序（每一步都不能省）</h2>
 * <ol>
 *   <li><b>注册表必须已封印</b>：没封印说明启动链还没走完，此时登记表可能继续变化 ——
 *       预检通过之后新加的表会漏合；</li>
 *   <li><b>拒绝玩家库表名</b>：本类<b>绝不触碰任何 {@code user_z*} 玩家库</b>。
 *       玩家资产「1 原始服 = 1 独立库、合服终身 0 迁移」，合服时一行玩家数据都不该被搬；
 *       这条在代码里检查表名前缀，而不是靠注释提醒；</li>
 *   <li><b>预检</b>：{@link ZoneMergeRegistry#validateAgainstTables} 检出「库里有表但没登记」——
 *       那是唯一能拦住「源库删掉、这张表从未被读过」的检查；</li>
 *   <li><b>逐表搬运</b>：按登记顺序执行，任何一张表抛异常就中止整次合服（不提供部分成功）。</li>
 * </ol>
 *
 * <h2>为什么「没配迁移器」要抛而不是跳过</h2>
 * 跳过等于这张表不搬，而调用方随后会删掉源库 —— 与漏登记是同一个后果。
 * 所以登记了策略却没有对应迁移器，属于装配缺陷，必须在合服开始前就炸。
 *
 * <h2>为什么报表按登记顺序</h2>
 * 合服预检报表也按登记顺序打印；两张表顺序一致，运维才能逐行对账「预检说会搬 X 行，实际搬了 X 行」。
 *
 * <p><b>并发</b>：不可变（注册表封印后只读、迁移器表只读）；但一次合服本身不应并发执行 ——
 * 互斥由调用方（合服任务）保证，本类不加锁（同一张表并发搬两次会让计数翻倍）。
 */
public final class ZoneMergeExecutor {

    /** 玩家资产库的表名前缀：合服永不搬运。 */
    static final String PLAYER_DB_TABLE_PREFIX = "user_z";

    private final ZoneMergeRegistry registry;

    private final Map<String, ZoneTableMerger> mergersByTable;

    /**
     * @param registry       已登记（建议已封印）的合服策略表
     * @param mergersByTable 表名 → 迁移器；表名必须全小写下划线（与登记口径一致）
     */
    public ZoneMergeExecutor(ZoneMergeRegistry registry, Map<String, ZoneTableMerger> mergersByTable) {
        this.registry = Objects.requireNonNull(registry, "registry 不能为 null");
        Map<String, ZoneTableMerger> copy = new LinkedHashMap<String, ZoneTableMerger>();
        if (mergersByTable != null) {
            for (Map.Entry<String, ZoneTableMerger> entry : mergersByTable.entrySet()) {
                String table = ZoneMergeRegistry.requireLowerSnakeCase(entry.getKey());
                if (entry.getValue() == null) {
                    throw new IllegalArgumentException("<ZoneMergeExecutor> 迁移器为 null：table=" + table);
                }
                copy.put(table.toLowerCase(Locale.ROOT), entry.getValue());
            }
        }
        this.mergersByTable = Collections.unmodifiableMap(copy);
    }

    /**
     * 执行一次合服搬运。
     *
     * @param context      源/目标单元与批大小
     * @param sourceDb     源单元库（{@code zone_u<from>}）
     * @param targetDb     目标单元库（{@code zone_u<to>}）
     * @param sourceTables 源库里<b>实际存在的表名</b>（大小写不敏感；用于预检漏登记）
     * @return 逐表搬运报表
     * @throws IllegalStateException 注册表未封印、出现玩家库表名、有表没登记策略、
     *                               或登记了策略但没有迁移器
     */
    public ZoneMergeReport merge(ZoneMergeContext context, SqlExecutor sourceDb, SqlExecutor targetDb,
                                 Collection<String> sourceTables) {
        Objects.requireNonNull(context, "context 不能为 null");
        Objects.requireNonNull(sourceDb, "sourceDb 不能为 null");
        Objects.requireNonNull(targetDb, "targetDb 不能为 null");
        if (!registry.sealed()) {
            throw new IllegalStateException("<ZoneMergeExecutor> 注册表还没有封印（seal()）："
                    + "合服期间登记表变化会让「预检通过 → 开始搬运」之间新加的表漏合。先完成启动链再合服");
        }
        List<String> normalizedTables = normalizeTables(sourceTables);
        registry.validateAgainstTables(normalizedTables);

        List<TableMergeResult> results = new ArrayList<TableMergeResult>();
        for (ZoneMergeParticipant participant : registry.participants()) {
            String table = participant.tableName();
            if (!normalizedTables.contains(table)) {
                // 反向允许：登记了但库里还没这张表（新功能尚未建表），合服时跳过
                continue;
            }
            ZoneTableMerger merger = mergersByTable.get(table);
            if (merger == null) {
                throw new IllegalStateException("<ZoneMergeExecutor> 表已登记合服策略但没有配置迁移器：table="
                        + table + " policy=" + participant.policy().name()
                        + "。跳过等于这张表不搬、而源库随后会被删除 —— 必须先装配迁移器");
            }
            results.add(merger.merge(participant, sourceDb, targetDb, context));
        }
        return new ZoneMergeReport(context, results);
    }

    /**
     * 归一化表名并做红线检查。
     *
     * <p>不 trim：库返回的表名不会带空白，真带上了说明有人手工建错了 —— 让它以「未登记」的形式暴露，
     * 而不是悄悄按 trim 后的名字当成另一张表。
     */
    private static List<String> normalizeTables(Collection<String> sourceTables) {
        List<String> normalized = new ArrayList<String>();
        if (sourceTables == null) {
            return normalized;
        }
        for (String table : sourceTables) {
            if (table == null || table.isBlank()) {
                continue;
            }
            if (table.indexOf('.') >= 0) {
                throw new IllegalStateException("<ZoneMergeExecutor> 表名不能带库名（严禁跨库 SQL）：table="
                        + table + "。源与目标是两个独立实例，跨库语句在开发环境能跑、上线才失败");
            }
            String lower = table.toLowerCase(Locale.ROOT);
            if (lower.startsWith(PLAYER_DB_TABLE_PREFIX)) {
                throw new IllegalStateException("<ZoneMergeExecutor> 拒绝搬运玩家库表：table=" + table
                        + "。玩家资产 1 原始服 = 1 独立库、合服终身 0 迁移 —— 合服器绝不触碰 user_z*");
            }
            normalized.add(lower);
        }
        return normalized;
    }

    /** 已装配的迁移器表名（诊断用）。 */
    public java.util.Set<String> mergedTables() {
        return mergersByTable.keySet();
    }

    @Override
    public String toString() {
        return "ZoneMergeExecutor[registry=" + registry + " mergers=" + mergersByTable.keySet() + ']';
    }
}
