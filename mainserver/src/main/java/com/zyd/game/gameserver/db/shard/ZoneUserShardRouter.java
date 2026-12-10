package com.zyd.game.gameserver.db.shard;

import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

import com.zyd.game.gameserver.zone.config.UserDbRouteTable;
import com.zyd.game.gameserver.zone.config.ZoneUserIdCodec;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>新模型的生产主力路由</b>：{@code userId → 十进制区号前缀 → user_z<originZoneId>.<table>}。
 *
 * <h2>为什么由它承担「玩家资产落哪个库」</h2>
 * 玩家 id 的编码（{@link ZoneUserIdCodec}）已经把原始区号写进了十进制前缀，
 * 于是「这个人属于哪个区」不需要查表、不需要缓存；剩下的只有一步「区号 → 库别名」，
 * 那是 {@link UserDbRouteTable} 的唯一职责（含已合服老区：老区玩家永远落 {@code user_z<老区号>}）。
 * 本类只是把这两步接起来，<b>不引入第三套算法</b>。
 *
 * <h2>两个注入点为什么是 Supplier / Function</h2>
 * <ul>
 *   <li>{@code Supplier<UserDbRouteTable>}：路由表随 {@code ZoneTopologySnapshot} 整份替换。
 *       若构造期把表取出来存住，热更之后本类还在用旧表 —— 表现是「新区玩家查不到库」，
 *       而日志里没有任何异常。每次路由都现取，热更立刻生效；</li>
 *   <li>{@code Function<String, SqlExecutor>}：生产传 {@code DbManager::asSqlExecutor} ——
 *       复用已建连接池（懒建），<b>绝不每次新建池</b>（云 RDS 的连接配额是硬上限）。</li>
 * </ul>
 *
 * <h2>失败语义</h2>
 * 区号未登记、或玩家 id 不是合法编码，一律抛 {@link IllegalStateException} /
 * {@link IllegalArgumentException} 并带上 {@code userId} 与反解出的 {@code originZoneId} ——
 * 返回 {@code null} 会把失败点推到一次莫名其妙的空指针上，而那时已经分不清是哪个用户。
 *
 * <p><b>并发</b>：不可变；{@code Supplier} 与 {@code Function} 必须线程安全
 * （{@code ZoneTopologySnapshot} 的读与 {@code DbManager} 的读都是无锁快路径）。
 */
public final class ZoneUserShardRouter implements UserShardRouter {

    private final Supplier<UserDbRouteTable> routeTableSupplier;

    private final Function<String, SqlExecutor> executorLookup;

    private final String tableName;

    /**
     * @param routeTableSupplier 当前路由表（随热更整份替换；不能返回 null）
     * @param executorLookup     库别名 → 数据层（生产传 {@code DbManager::asSqlExecutor}）
     * @param tableName          表名，<b>必须全小写下划线</b>（云 RDS 大小写敏感实例）
     */
    public ZoneUserShardRouter(Supplier<UserDbRouteTable> routeTableSupplier,
                               Function<String, SqlExecutor> executorLookup,
                               String tableName) {
        this.routeTableSupplier = Objects.requireNonNull(routeTableSupplier, "routeTableSupplier 不能为 null");
        this.executorLookup = Objects.requireNonNull(executorLookup, "executorLookup 不能为 null");
        this.tableName = requireLowerSnakeCase(tableName);
    }

    @Override
    public String targetOf(long userId) {
        UserDbRouteTable table = routeTableSupplier.get();
        if (table == null) {
            throw new IllegalStateException("<ZoneUserShardRouter> 路由表不可用（拓扑还没加载？）：userId="
                    + userId + " table=" + tableName);
        }
        Optional<String> alias = table.userDbAliasOfUser(userId);
        if (alias.isEmpty()) {
            int originZoneId = ZoneUserIdCodec.originZoneIdOf(userId);
            throw new IllegalStateException("<ZoneUserShardRouter> 玩家没有对应的资产库：userId=" + userId
                    + " originZoneId=" + originZoneId + " table=" + tableName
                    + "。区号未登记 —— 先查资源库的区服配置与合服记录，不要靠重试绕过");
        }
        return alias.get() + "." + tableName;
    }

    @Override
    public SqlExecutor databaseFor(String targetId) {
        if (targetId == null || targetId.isBlank()) {
            throw new IllegalStateException("<ZoneUserShardRouter> 目标标识为空：table=" + tableName);
        }
        int dot = targetId.lastIndexOf('.');
        if (dot <= 0 || dot == targetId.length() - 1) {
            throw new IllegalStateException("<ZoneUserShardRouter> 目标标识里没有库别名：" + targetId
                    + "（期望形如 <库别名>." + tableName + "）");
        }
        String alias = targetId.substring(0, dot);
        SqlExecutor executor = executorLookup.apply(alias);
        if (executor == null) {
            throw new IllegalStateException("<ZoneUserShardRouter> 库别名没有对应的数据层：" + alias
                    + "（DbManager 里没登记这个库？）");
        }
        return executor;
    }

    /** 表名合法性：全小写下划线（不依赖 {@code lower_case_table_names=1}）。 */
    private static String requireLowerSnakeCase(String tableName) {
        if (tableName == null || tableName.isBlank()) {
            throw new IllegalArgumentException("<ZoneUserShardRouter> tableName 不能为空");
        }
        String trimmed = tableName.trim();
        if (!trimmed.matches("[a-z][a-z0-9_]*")) {
            throw new IllegalArgumentException("<ZoneUserShardRouter> tableName 必须全小写下划线："
                    + tableName + "（云 RDS 上大小写敏感实例会找不到表）");
        }
        return trimmed;
    }

    @Override
    public String toString() {
        return "ZoneUserShardRouter[" + tableName + "]";
    }
}
