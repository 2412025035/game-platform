package com.zyd.game.gameserver.ops.ddl;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

import com.zyd.game.gameserver.db.config.ConnPoolSpec;
import com.zyd.game.gameserver.db.config.DbGroupSpec;
import com.zyd.game.gameserver.db.config.DbSpec;
import com.zyd.game.gameserver.db.config.ResourceDbConfigLoader;
import com.zyd.game.jdbc.Jdbc;

/**
 * <b>发现要执行 DDL 的库</b>：实例来自资源库的库组配置，库名来自实例上的实际库列表。
 *
 * <h2>两步，各有唯一真源</h2>
 * <ol>
 *   <li><b>实例（地址 + 账号）</b>：{@link ResourceDbConfigLoader} 把 {@code LogicDbSource} /
 *       {@code PhysicalDbSource} / {@code resourceconf} 读成 {@code DbGroupSpec}。URL 的
 *       {@code ${IP}/${Port}} 替换与口令解密都在那里，本类<b>不重复实现</b>；</li>
 *   <li><b>库名</b>：对每个实例跑 {@code SHOW DATABASES}，按 {@link DdlScope} 过滤。
 *       配置里没有的库也能被发现（刚开的服还没登记时也能建表），但<b>实例</b>必须先登记 ——
 *       否则拿不到地址与账号。</li>
 * </ol>
 *
 * <h2>为什么只处理「已登记过的库组」</h2>
 * {@code ResourceDbConfigLoader} 会按 {@code availableDbGroups} 过滤。这是刻意的：
 * 服务端用不到的库不需要 DDL，而「哪些库该存在」若有两个答案，运维就不知道该信哪个。
 *
 * <h2>失败方向</h2>
 * <ul>
 *   <li>一个库组里的库配了<b>多个连接池</b>（主从）→ 直接抛：DDL 该往主库还是从库执行没有唯一答案，
 *       猜一个会把只读实例改坏；</li>
 *   <li>扫描某个实例失败 → 直接抛（带实例名）：跳过该实例会让「它的库没建表」变成静默的空档。</li>
 * </ul>
 *
 * <p><b>并发</b>：无状态（只持配置来源与扫描器），可共享。
 */
public final class DdlTargetDiscovery {

    private final Supplier<List<DbGroupSpec>> groupSupplier;

    private final DdlDatabaseScanner scanner;

    /**
     * @param groupSupplier 库组配置来源（生产：{@code () -> ResourceDbConfigLoader.load(jdbc, appScopes)}）
     * @param scanner       实例 → 库名列表
     */
    public DdlTargetDiscovery(Supplier<List<DbGroupSpec>> groupSupplier, DdlDatabaseScanner scanner) {
        this.groupSupplier = Objects.requireNonNull(groupSupplier, "groupSupplier");
        this.scanner = Objects.requireNonNull(scanner, "scanner");
    }

    /** 生产装配：库组配置来自资源库连接。 */
    public static DdlTargetDiscovery of(Jdbc resourceJdbc, String[] appScopes, DdlDatabaseScanner scanner) {
        Objects.requireNonNull(resourceJdbc, "resourceJdbc");
        String[] scopes = appScopes == null ? new String[0] : appScopes.clone();
        return new DdlTargetDiscovery(() -> ResourceDbConfigLoader.load(resourceJdbc, scopes), scanner);
    }

    /**
     * 单库范围（{@code resource} / {@code config} / …）的计划：实例来自调用方给的连接，库名来自 scope。
     *
     * <p>单库不扫实例：库名是固定的，扫一遍只会让「库不存在」变成空计划 ——
     * 而空计划在 {@link DdlBatchMain} 里被当成「没有匹配的库」直接失败，
     * 报错会指向「scope 写错了」，掩盖真正的原因（连错了实例 / 库没建）。
     * 这里直接把库名放进计划，执行期在 {@code setCatalog} 失败时给出准确错误。
     *
     * @param instance 目标实例（URL + 账号 + 口令）
     * @param scope    单库范围
     * @throws IllegalArgumentException scope 是分片范围（应先 {@link #discover(DdlScope)}）
     */
    public static DdlPlan single(DdlInstance instance, DdlScope scope) {
        Objects.requireNonNull(instance, "instance");
        Objects.requireNonNull(scope, "scope");
        if (scope.isSharded()) {
            throw new IllegalArgumentException("<DdlTargetDiscovery> 分片范围要先扫实例：scope=" + scope.cliValue());
        }
        Map<DdlInstance, Collection<String>> plan = new LinkedHashMap<DdlInstance, Collection<String>>();
        plan.put(instance, scope.databases());
        return DdlPlan.of(plan);
    }

    /**
     * 发现计划。
     *
     * @param scope 作用范围（玩家库 / 单元库 / 两者）
     * @return 计划；没有匹配的库时返回 {@link DdlPlan#empty()}（由调用方决定「空即失败」）
     * @throws SQLException             扫描实例失败
     * @throws IllegalStateException    某个库配了多个连接池（主从）
     */
    public DdlPlan discover(DdlScope scope) throws SQLException {
        Objects.requireNonNull(scope, "scope");
        if (!scope.isSharded()) {
            throw new IllegalArgumentException("<DdlTargetDiscovery> 单库范围不扫实例，用 single(...)：scope="
                    + scope.cliValue());
        }
        Map<DdlInstance, LinkedHashSet<String>> instances = collectInstances(groupSupplier.get());
        Map<DdlInstance, Collection<String>> plan = new LinkedHashMap<DdlInstance, Collection<String>>();
        for (DdlInstance instance : instances.keySet()) {
            List<String> databases = new ArrayList<String>();
            for (String database : scanner.listDatabases(instance)) {
                if (scope.matches(database)) {
                    databases.add(database);
                }
            }
            if (!databases.isEmpty()) {
                plan.put(instance, databases);
            }
        }
        return DdlPlan.of(plan);
    }

    /**
     * 从库组配置里收集实例（去重）。
     *
     * <p>同一个实例会被多个逻辑库引用（基线里 14 个逻辑库都指向同一个物理库），
     * 所以这里必须去重 —— 否则同一个实例会被扫描 N 次、报告里也会重复列出。
     */
    private static Map<DdlInstance, LinkedHashSet<String>> collectInstances(List<DbGroupSpec> groups) {
        Map<DdlInstance, LinkedHashSet<String>> instances = new LinkedHashMap<DdlInstance, LinkedHashSet<String>>();
        if (groups == null) {
            return instances;
        }
        for (DbGroupSpec group : groups) {
            if (group == null) {
                continue;
            }
            for (DbSpec db : group.dbs()) {
                List<ConnPoolSpec> pools = db.connPools();
                if (pools.isEmpty()) {
                    // 没有可用连接池：该库在服务端也用不了，DDL 无从下手。跳过并留给上层判断是否为空计划。
                    continue;
                }
                if (pools.size() > 1) {
                    throw new IllegalStateException("<DdlTargetDiscovery> 库「" + db.aliasName()
                            + "」（组=" + group.groupName() + "）配了 " + pools.size()
                            + " 个连接池（主从）：DDL 该写主库还是从库没有唯一答案，拒绝猜测");
                }
                ConnPoolSpec pool = pools.get(0);
                DdlInstance instance = new DdlInstance(pool.url(), pool.user(), pool.password());
                instances.computeIfAbsent(instance, key -> new LinkedHashSet<String>());
            }
        }
        return instances;
    }
}
