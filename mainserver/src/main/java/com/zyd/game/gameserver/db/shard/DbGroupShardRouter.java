package com.zyd.game.gameserver.db.shard;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.db.runtime.DbGroup;
import com.zyd.game.gameserver.db.runtime.DbSqlExecutor;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>把 {@link DbGroup} 适配成 {@link ShardRouter}</b>：给「账户 / 配置 / 战区」这类
 * 仍由库组选库的表用，也让老代码可以逐步迁到 {@link ShardedStore}。
 *
 * <h2>目标标识</h2>
 * {@code 库名.表名}。{@link #targetOf(long)} 先让库组选库，再把「目标 → Db」缓存起来；
 * {@link #databaseFor(String)} 优先用这份缓存，缓存没有时才按别名查一次
 * {@code dbLookup}（生产传 {@code DbManager::getDb}）。
 *
 * <h2>为什么不直接返回 DbGroup</h2>
 * 调用方需要的是「目标 + 数据层」，并且希望每条 SQL 的日志里带目标。
 * 直接持有 {@code DbGroup} 时，路由决定散落在每次 {@code getDb(id)} 上，
 * 也没有统一的目标标识可用于批量聚合。
 *
 * <h2>失败语义</h2>
 * 库组选不出库（合法 id 但库没登记）→ 抛并带分片键与库组；目标别名不认识 →
 * 抛并带目标。与其它路由一致，<b>绝不回落到默认库</b>。
 *
 * <p><b>并发</b>：两个缓存都是 {@link ConcurrentHashMap}；库组对象不可变，线程安全。
 */
public final class DbGroupShardRouter implements ShardRouter {

    private final DbGroup group;

    private final Function<String, Db> dbLookup;

    private final String tableName;

    private final ConcurrentHashMap<String, Db> dbsByTarget = new ConcurrentHashMap<String, Db>();

    private final ConcurrentHashMap<String, SqlExecutor> executorsByTarget =
            new ConcurrentHashMap<String, SqlExecutor>();

    /**
     * @param group     库组（按分片键选库）
     * @param dbLookup  库别名 → 库（缓存未命中时的兜底；不能返回 {@code null}）
     * @param tableName 表名（写进目标标识，也是批量聚合的边界）
     */
    public DbGroupShardRouter(DbGroup group, Function<String, Db> dbLookup, String tableName) {
        this.group = Objects.requireNonNull(group, "group 不能为 null");
        this.dbLookup = Objects.requireNonNull(dbLookup, "dbLookup 不能为 null");
        if (tableName == null || tableName.isBlank()) {
            throw new IllegalArgumentException("tableName 不能为空：它是目标标识的一部分");
        }
        this.tableName = tableName.trim();
    }

    @Override
    public String targetOf(long shardKey) {
        Db db = group.getDb(shardKey);
        if (db == null) {
            throw new IllegalStateException("<DbGroupShardRouter> 分片键在库组里没有对应的库：key=" + shardKey
                    + " group=" + group.getName() + " table=" + tableName
                    + "（分片键合法但库没登记；不要靠重试绕过）");
        }
        String targetId = db.getName() + "." + tableName;
        dbsByTarget.putIfAbsent(targetId, db);
        return targetId;
    }

    @Override
    public SqlExecutor databaseFor(String targetId) {
        SqlExecutor cached = executorsByTarget.get(targetId);
        if (cached != null) {
            return cached;
        }
        Db db = dbsByTarget.get(targetId);
        if (db == null) {
            String alias = aliasOf(targetId);
            db = dbLookup.apply(alias);
            if (db == null) {
                throw new IllegalStateException("<DbGroupShardRouter> 库别名没有对应的库：alias=" + alias
                        + " target=" + targetId + " group=" + group.getName());
            }
            dbsByTarget.putIfAbsent(targetId, db);
        }
        final Db resolved = db;
        return executorsByTarget.computeIfAbsent(targetId, id -> new DbSqlExecutor(resolved));
    }

    @Override
    public String defaultTargetId() {
        Db db = group.getDefaultDb();
        if (db == null) {
            throw new IllegalStateException("<DbGroupShardRouter> 库组没有默认库：group=" + group.getName()
                    + " table=" + tableName);
        }
        String targetId = db.getName() + "." + tableName;
        dbsByTarget.putIfAbsent(targetId, db);
        return targetId;
    }

    /**
     * 库组里的全部库（建表用）。
     *
     * <p><b>会建出全部连接池</b>：{@code DbGroup#getDbs()} 返回的是真实 {@code Db}，
     * 每一条都会触发懒建。这是 {@code createTableIfNotExists} 这类启动期动作的预期代价，
     * 不要放进每请求路径（只想计数时用 {@code getDbCount()}）。
     */
    @Override
    public List<String> allTargetIds() {
        List<String> targets = new ArrayList<String>();
        for (Db db : group.getDbs()) {
            if (db == null) {
                continue;
            }
            String targetId = db.getName() + "." + tableName;
            dbsByTarget.putIfAbsent(targetId, db);
            targets.add(targetId);
        }
        return Collections.unmodifiableList(targets);
    }

    private static String aliasOf(String targetId) {
        if (targetId == null || targetId.isBlank()) {
            throw new IllegalStateException("<DbGroupShardRouter> 目标标识为空");
        }
        int dot = targetId.lastIndexOf('.');
        if (dot <= 0 || dot == targetId.length() - 1) {
            throw new IllegalStateException("<DbGroupShardRouter> 目标标识里没有库别名：" + targetId
                    + "（期望形如 <库别名>.<表名>）");
        }
        return targetId.substring(0, dot);
    }

    @Override
    public String toString() {
        return "DbGroupShardRouter[" + group.getName() + "." + tableName + "]";
    }
}
