package com.zyd.game.gameserver.db.shard;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

import com.zyd.game.gameserver.db.runtime.DbManager;
import com.zyd.game.gameserver.zone.config.UserDbRouteTable;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * {@link UserShardCatalog} 的实现：直接架在 {@link UserDbRouteTable} 上。
 *
 * <h2>为什么和 {@link ZoneUserShardRouter} 分开</h2>
 * {@code ZoneUserShardRouter} 强制表名全小写下划线（新模型的表），而本类要服务
 * 历史表（例如 {@code UserData}、{@code UserPlayState}）—— 它们不是小写下划线，
 * 但分片规则是同一张 {@code UserDbRouteTable}。所以这里只校验「表名非空」，
 * 大小写约定留给建表脚本。
 *
 * <h2>热更</h2>
 * 路由表用 {@link Supplier} 每次现取，不缓存快照：合服/新增区之后必须立刻生效，
 * 缓存成字段的表现是「新区玩家查不到库」，而日志里没有任何异常。
 *
 * <p><b>并发</b>：不可变（只持有 Supplier / 函数 / 表名），线程安全。
 */
public final class RouteTableUserShardCatalog implements UserShardCatalog {

    private final Supplier<UserDbRouteTable> routeTableSupplier;

    private final Function<String, SqlExecutor> executorLookup;

    private final String tableName;

    /**
     * @param routeTableSupplier 当前路由表（随热更整份替换；不能返回 {@code null}）
     * @param executorLookup     库别名 → 数据层（生产传 {@code DbManager::asSqlExecutor}）
     * @param tableName          表名（写进目标标识；允许历史驼峰表名）
     */
    public RouteTableUserShardCatalog(Supplier<UserDbRouteTable> routeTableSupplier,
                                      Function<String, SqlExecutor> executorLookup,
                                      String tableName) {
        this.routeTableSupplier = Objects.requireNonNull(routeTableSupplier, "routeTableSupplier 不能为 null");
        this.executorLookup = Objects.requireNonNull(executorLookup, "executorLookup 不能为 null");
        if (tableName == null || tableName.isBlank()) {
            throw new IllegalArgumentException("tableName 不能为空：它是目标标识的一部分");
        }
        this.tableName = tableName.trim();
    }

    /** 生产装配：执行器走 {@link DbManager}（懒建池、与库共享同一连接池）。 */
    public static RouteTableUserShardCatalog of(Supplier<UserDbRouteTable> routeTableSupplier, String tableName) {
        return new RouteTableUserShardCatalog(routeTableSupplier,
                DbManager.getInstance()::asSqlExecutor, tableName);
    }

    @Override
    public String targetOf(long userId) {
        UserDbRouteTable table = requireTable(userId);
        Optional<String> alias = table.userDbAliasOfUser(userId);
        if (alias.isEmpty()) {
            throw new IllegalStateException("<RouteTableUserShardCatalog> 玩家没有对应的资产库：userId=" + userId
                    + " table=" + tableName
                    + "。区号未登记 —— 先查资源库的区服配置与合服记录，不要靠重试绕过");
        }
        return alias.get() + "." + tableName;
    }

    @Override
    public SqlExecutor databaseFor(String targetId) {
        if (targetId == null || targetId.isBlank()) {
            throw new IllegalStateException("<RouteTableUserShardCatalog> 目标标识为空：table=" + tableName);
        }
        int dot = targetId.lastIndexOf('.');
        if (dot <= 0 || dot == targetId.length() - 1) {
            throw new IllegalStateException("<RouteTableUserShardCatalog> 目标标识里没有库别名：" + targetId
                    + "（期望形如 <库别名>." + tableName + "）");
        }
        String alias = targetId.substring(0, dot);
        SqlExecutor executor = executorLookup.apply(alias);
        if (executor == null) {
            throw new IllegalStateException("<RouteTableUserShardCatalog> 库别名没有对应的数据层：" + alias
                    + "（DbManager 里没登记这个库？）");
        }
        return executor;
    }

    @Override
    public List<String> targetIdsOfUnit(int unitId) {
        return targetsOf(requireTable().userDbAliasesOfUnit(unitId));
    }

    @Override
    public List<String> allTargetIds() {
        return targetsOf(requireTable().allUserDbAliases());
    }

    @Override
    public String defaultTargetId() {
        List<String> all = allTargetIds();
        if (all.isEmpty()) {
            throw new IllegalStateException("<RouteTableUserShardCatalog> 路由表为空，没有默认目标：table="
                    + tableName + "（拓扑还没加载？）");
        }
        return all.get(0);
    }

    private List<String> targetsOf(List<String> aliases) {
        List<String> targets = new ArrayList<String>(aliases.size());
        for (String alias : aliases) {
            targets.add(alias + "." + tableName);
        }
        return Collections.unmodifiableList(targets);
    }

    private UserDbRouteTable requireTable() {
        UserDbRouteTable table = routeTableSupplier.get();
        if (table == null) {
            throw new IllegalStateException("<RouteTableUserShardCatalog> 路由表不可用（拓扑还没加载？）：table="
                    + tableName);
        }
        return table;
    }

    private UserDbRouteTable requireTable(long userId) {
        UserDbRouteTable table = routeTableSupplier.get();
        if (table == null) {
            throw new IllegalStateException("<RouteTableUserShardCatalog> 路由表不可用（拓扑还没加载？）：userId="
                    + userId + " table=" + tableName);
        }
        return table;
    }

    @Override
    public String toString() {
        return "RouteTableUserShardCatalog[" + tableName + "]";
    }
}
