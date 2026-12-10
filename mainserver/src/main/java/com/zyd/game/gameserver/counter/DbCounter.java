package com.zyd.game.gameserver.counter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.zyd.game.gameserver.db.runtime.DbGroup;
import com.zyd.game.gameserver.db.shard.DbGroupShardRouter;
import com.zyd.game.gameserver.db.shard.ShardRouter;
import com.zyd.game.gameserver.db.shard.ShardedStore;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>计数器</b>：一行一个计数，列是 {@code (主键列, Key, Counter, ExpireDatetime)}。
 *
 * <h2>表结构（第一次用之前建一次）</h2>
 * <pre>
 * CREATE TABLE `C_XxxCounter`(
 *   `UserId` bigint NOT NULL,
 *   `Key`    varchar(200) CHARACTER SET utf8 COLLATE utf8_bin NOT NULL,
 *   `Counter` bigint NOT NULL,
 *   `ExpireDatetime` datetime DEFAULT NULL,
 *   PRIMARY KEY (`UserId`,`Key`)
 * ) ENGINE=InnoDB DEFAULT CHARSET=utf8
 * </pre>
 * 用 {@link #createTableIfNotExists()} 生成。
 *
 * <h2>三条实现约定（改之前先读）</h2>
 * <ul>
 *   <li><b>自增是单条 SQL</b>：{@code INSERT ... ON DUPLICATE KEY UPDATE Counter = <基准> + VALUES(Counter)}。
 *       不是「读出来加一再写回去」—— 后者在并发下会丢更新，而计数器丢更新是静默的
 *       （值偏小，没有任何报错）；</li>
 *   <li><b>过期即归零</b>：{@code 基准 = IF(ExpireDatetime <= NOW(), 0, Counter)}。
 *       于是「每日登录次数」这类计数不需要额外的清零任务 —— 过期时间一到，下一次自增就从 0 开始；</li>
 *   <li><b>{@code Key} 用 {@code utf8_bin}</b>：{@code key} 是契约名，
 *       {@code utf8_general_ci} 会把 {@code Gold} 与 {@code gold} 合成一行（静默串数据）。</li>
 * </ul>
 *
 * <h2>不负责选库</h2>
 * 一个实例对应「一张表 + 一个路由」。按 {@code id} 选库交给 {@link ShardRouter}
 * （user / zone 计数器用玩家/区服路由，account/config/warzone 用 {@link DbGroupShardRouter}）——
 * 同一个 {@code id} 的计数永远落在同一个库，并且每条 SQL 的日志里带目标。
 *
 * <p><b>并发</b>：只读字段；{@code Db} 的线程安全由连接池保证，自增的原子性由单条 SQL 保证。
 */
public final class DbCounter implements Counter {

    private static final String CREATE_TABLE =
            "CREATE TABLE IF NOT EXISTS `%s`(`%s` bigint(20) NOT NULL, "
                    + "`Key` varchar(200) CHARACTER SET utf8 COLLATE utf8_bin NOT NULL, "
                    + "`Counter` bigint(20) NOT NULL, `ExpireDatetime` datetime DEFAULT NULL, "
                    + "PRIMARY KEY (`%s`,`Key`)) ENGINE=InnoDB DEFAULT CHARSET=utf8";

    /** 读一个：过期读成 0（与「没有这个 key」同一形态，调用方不用分两种情况）。 */
    private static final String SELECT =
            "SELECT IF(`ExpireDatetime` IS NOT NULL AND `ExpireDatetime` <= NOW(), 0, `Counter`) AS `Counter`"
                    + " FROM `%s` WHERE `%s` = ? AND `Key` = ?";

    private static final String SELECT_IN =
            "SELECT `Key`, IF(`ExpireDatetime` IS NOT NULL AND `ExpireDatetime` <= NOW(), 0, `Counter`) AS `Counter`"
                    + " FROM `%s` WHERE `%s` = ? AND `Key` IN (%s)";

    private static final String UPSERT =
            "INSERT INTO `%s`(`%s`,`Key`,`Counter`,`ExpireDatetime`) VALUES(?,?,?,NULL) "
                    + "ON DUPLICATE KEY UPDATE `Counter` = VALUES(`Counter`), "
                    + "`ExpireDatetime` = VALUES(`ExpireDatetime`)";

    private static final String UPSERT_EXPIRE_AT =
            "INSERT INTO `%s`(`%s`,`Key`,`Counter`,`ExpireDatetime`) VALUES(?,?,?,FROM_UNIXTIME(?)) "
                    + "ON DUPLICATE KEY UPDATE `Counter` = VALUES(`Counter`), "
                    + "`ExpireDatetime` = VALUES(`ExpireDatetime`)";

    /**
     * 自增：过期则从 0 开始（{@code IF(expired, 0, Counter)} 就是「归零」那一步）。
     *
     * <p><b>必须同时把过期的 {@code ExpireDatetime} 清掉</b>，否则「归零」只在 SQL 里发生、
     * 读的时候又被 {@code ExpireDatetime <= NOW()} 判成 0 —— 表现为「自增了但读出来还是 0」。
     * 实测过这条（{@code DbCounterTest#expiredCounterReadsAsZeroAndIncrRestartsFromZero}）。
     * 清的时候要带条件：<b>只有已过期的才清</b>，否则「每日计数」在当天自增时会把过期时间抹掉，
     * 于是再也不过期。
     */
    private static final String INCR =
            "INSERT INTO `%s`(`%s`,`Key`,`Counter`,`ExpireDatetime`) VALUES(?,?,?,NULL) "
                    + "ON DUPLICATE KEY UPDATE `Counter` = "
                    + "IF(`ExpireDatetime` IS NOT NULL AND `ExpireDatetime` <= NOW(), 0, `Counter`) "
                    + "+ VALUES(`Counter`), "
                    + "`ExpireDatetime` = IF(`ExpireDatetime` IS NOT NULL AND `ExpireDatetime` <= NOW(), "
                    + "NULL, `ExpireDatetime`)";

    private static final String INCR_EXPIRE_AT =
            "INSERT INTO `%s`(`%s`,`Key`,`Counter`,`ExpireDatetime`) VALUES(?,?,?,FROM_UNIXTIME(?)) "
                    + "ON DUPLICATE KEY UPDATE `Counter` = "
                    + "IF(`ExpireDatetime` IS NOT NULL AND `ExpireDatetime` <= NOW(), 0, `Counter`) "
                    + "+ VALUES(`Counter`), `ExpireDatetime` = VALUES(`ExpireDatetime`)";

    private static final String DELETE =
            "DELETE FROM `%s` WHERE `%s` = ? AND `Key` = ?";

    private final String name;

    private final ShardRouter router;

    private final ShardedStore<SqlExecutor> shards;

    private final String tableName;

    private final String idColumnName;

    private final String selectSql;

    private final String selectInTemplate;

    private final String upsertSql;

    private final String upsertExpireAtSql;

    private final String incrSql;

    private final String incrExpireAtSql;

    private final String deleteSql;

    /**
     * 旧构造：库组 + 单表。内部包成 {@link DbGroupShardRouter}，选库行为与改造前一致。
     *
     * @param name         计数器名（日志用）
     * @param dbGroup      库组（按 id 选库）
     * @param tableName    表名，例如 {@code C_UserCounter}
     * @param idColumnName 主键列名，例如 {@code UserId}；<b>必须是 bigint</b>
     */
    public DbCounter(String name, DbGroup dbGroup, String tableName, String idColumnName) {
        this(name, new DbGroupShardRouter(Objects.requireNonNull(dbGroup, "dbGroup"),
                alias -> {
                    throw new IllegalStateException("<DbCounter> 旧构造只支持由 targetOf/defaultTargetId 产生的目标："
                            + alias);
                }, tableName), tableName, idColumnName);
    }

    /**
     * 按路由构造（分片用）。
     *
     * @param name         计数器名（日志用）
     * @param router       分片路由（user / zone 计数器用对应路由；account/config/warzone 用
     *                     {@link DbGroupShardRouter}）
     * @param tableName    表名，例如 {@code C_UserCounter}
     * @param idColumnName 主键列名，例如 {@code UserId}；<b>必须是 bigint</b>
     */
    public DbCounter(String name, ShardRouter router, String tableName, String idColumnName) {
        this.name = Objects.requireNonNull(name, "name");
        this.router = Objects.requireNonNull(router, "router");
        this.tableName = Objects.requireNonNull(tableName, "tableName");
        this.idColumnName = Objects.requireNonNull(idColumnName, "idColumnName");
        this.shards = new ShardedStore<SqlExecutor>(router, (targetId, executor) -> executor);
        this.selectSql = String.format(SELECT, tableName, idColumnName);
        this.selectInTemplate = String.format(SELECT_IN, tableName, idColumnName, "%s");
        this.upsertSql = String.format(UPSERT, tableName, idColumnName);
        this.upsertExpireAtSql = String.format(UPSERT_EXPIRE_AT, tableName, idColumnName);
        this.incrSql = String.format(INCR, tableName, idColumnName);
        this.incrExpireAtSql = String.format(INCR_EXPIRE_AT, tableName, idColumnName);
        this.deleteSql = String.format(DELETE, tableName, idColumnName);
    }

    /** 建表（幂等）。表已存在时什么也不做。 */
    public void createTableIfNotExists() {
        createTableIfNotExistsInAllTargets();
    }

    /**
     * 在<b>每个分片</b>建表。
     *
     * <p><b>为什么不是只建一次</b>：按玩家/区服分片时，「表」存在于每个分片库里。
     * 只建默认分片的话，别的分片在第一次读写时报「表不存在」—— 而那时通常已经上线，
     * 且报错点是 SQL 而不是建表，很难联想到是建表漏了分片。
     *
     * <p>逐个目标执行、任一失败立即抛出并带上目标：建表是启动期/运维动作，
     * 静默跳过会让「某个分片缺表」潜伏到运行期。
     *
     * @throws IllegalStateException 某个分片建表失败（消息带目标标识）
     */
    public void createTableIfNotExistsInAllTargets() {
        String sql = String.format(CREATE_TABLE, tableName, idColumnName, idColumnName);
        for (String targetId : router.allTargetIds()) {
            try {
                shards.forTarget(targetId).update(sql);
            } catch (RuntimeException e) {
                throw new IllegalStateException("<DbCounter> 建表失败：name=" + name
                        + " table=" + tableName + " target=" + targetId
                        + "（不要跳过：跳过会让这个分片在运行期报「表不存在」）", e);
            }
        }
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public long getLong(long id, String key) {
        return shards.handleOf(id).store()
                .queryOne(selectSql, rs -> rs.getLong("Counter"), id, key)
                .orElse(0L);
    }

    @Override
    public int getInt(long id, String key) {
        return (int) getLong(id, key);
    }

    @Override
    public long incr(long id, String key, long increment) {
        shards.handleOf(id).store().update(incrSql, id, key, increment);
        // 自增与读回是两条语句：并发下这里可能读到别人加过的值。现有调用方都不需要「严格本值」，
        // 需要时改用「带版本号的条件更新」或数据库自增主键。
        return getLong(id, key);
    }

    @Override
    public void set(long id, String key, long value) {
        shards.handleOf(id).store().update(upsertSql, id, key, value);
    }

    @Override
    public void setAndExpireAtTimestamp(long id, String key, long value, long timestamp) {
        shards.handleOf(id).store().update(upsertExpireAtSql, id, key, value, timestamp / 1000L);
    }

    @Override
    public void incrAndExpireAtTimestamp(long id, String key, long increment, long timestamp) {
        shards.handleOf(id).store().update(incrExpireAtSql, id, key, increment, timestamp / 1000L);
    }

    @Override
    public Map<String, Long> getMap(long id, List<String> keys) {
        Map<String, Long> result = new LinkedHashMap<String, Long>();
        if (keys == null || keys.isEmpty()) {
            return result;
        }
        StringBuilder placeholders = new StringBuilder(keys.size() * 2);
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) {
                placeholders.append(',');
            }
            placeholders.append('?');
        }
        Object[] params = new Object[keys.size() + 1];
        params[0] = id;
        for (int i = 0; i < keys.size(); i++) {
            params[i + 1] = keys.get(i);
        }
        List<KeyAndCounter> rows = shards.handleOf(id).store().query(
                selectInTemplate.replace("%s", placeholders.toString()),
                rs -> new KeyAndCounter(rs.getString("Key"), rs.getLong("Counter")), params);
        for (KeyAndCounter row : rows) {
            result.put(row.key, row.counter);
        }
        return result;
    }

    @Override
    public boolean delete(long id, String key) {
        return shards.handleOf(id).store().update(deleteSql, id, key) > 0;
    }

    private static final class KeyAndCounter {

        final String key;

        final long counter;

        KeyAndCounter(String key, long counter) {
            this.key = key;
            this.counter = counter;
        }
    }
}
