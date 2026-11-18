package com.zyd.game.misc.objectstorage;

import java.sql.Blob;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import javax.sql.DataSource;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.RowMapper;

/**
 * <b>数据库实现</b>：一行一个对象，列是 {@code (主键列, Key, Data blob, ExpireDatetime)}。
 *
 * <h2>表结构（第一次用之前建一次）</h2>
 * <pre>
 * CREATE TABLE IF NOT EXISTS `OS_XxxObjectStorage`(
 *   `UserId`  bigint NOT NULL,
 *   `Key`     varchar(200) CHARACTER SET utf8 COLLATE utf8_bin NOT NULL,
 *   `Data`    blob,
 *   `ExpireDatetime` datetime DEFAULT NULL,
 *   PRIMARY KEY (`UserId`,`Key`)
 * ) ENGINE=InnoDB DEFAULT CHARSET=utf8
 * </pre>
 * 调用 {@link #createTableIfNotExists()} 生成（表名与主键列名在构造时给）。
 *
 * <h2>三个实现上的取舍</h2>
 * <ul>
 *   <li><b>{@code Key} 用 {@code utf8_bin} 排序规则</b>：{@code key} 是契约名，
 *       {@code utf8_general_ci} 会把 {@code Gold} 与 {@code gold} 当成同一行 ——
 *       那是「悄悄串数据」，比报错难查得多；</li>
 *   <li><b>{@code setObjectIfNotExists} 用单条 {@code INSERT IGNORE} 判「插没插进去」</b>，
 *       不用「先 {@code SELECT ... FOR UPDATE} 再写」的事务写法：游戏服按约定<b>不开显式事务</b>
 *       （见仓库规则 §八），而 {@code INSERT IGNORE} 返回的影响行数（1 / 0）就足以区分
 *       「刚写进去」和「已经有了」，且只占一条语句、不持锁到事务结束；</li>
 *   <li><b>过期靠读时过滤</b>（{@code ExpireDatetime > NOW()}），不靠删除：
 *       删除要额外一次写，而读的时候本来就要取行。</li>
 * </ul>
 *
 * <h2>不负责选库</h2>
 * 一个实例对应<b>一张表 + 一个 DataSource</b>。要按 id 分库，就由调用方按 id 选实例
 * （与其它存储端口一致）—— 本类不猜「这个 id 该去哪」。
 *
 * <p><b>并发</b>：只读字段；{@link Jdbc} 无可变状态，可跨线程共享。
 */
public final class JdbcObjectStorage implements ObjectStorage {

    private static final String CREATE_TABLE =
            "CREATE TABLE IF NOT EXISTS `%s`(`%s` bigint(20) NOT NULL, "
                    + "`Key` varchar(200) CHARACTER SET utf8 COLLATE utf8_bin NOT NULL, "
                    + "`Data` blob, `ExpireDatetime` datetime DEFAULT NULL, "
                    + "PRIMARY KEY (`%s`,`Key`)) ENGINE=InnoDB DEFAULT CHARSET=utf8";

    /** 读：过期即视为不存在（{@code IF(...)} 把过期行的 Data 变成 NULL，与「没有值」同一形态）。 */
    private static final String SELECT =
            "SELECT `Key`, IF(`ExpireDatetime` IS NOT NULL AND `ExpireDatetime` <= NOW(), NULL, `Data`) AS `Data`"
                    + " FROM `%s` WHERE `%s` = ? AND `Key` = ?";

    private static final String SELECT_IN =
            "SELECT `Key`, IF(`ExpireDatetime` IS NOT NULL AND `ExpireDatetime` <= NOW(), NULL, `Data`) AS `Data`"
                    + " FROM `%s` WHERE `%s` = ? AND `Key` IN (%s)";

    private static final String UPSERT =
            "INSERT INTO `%s`(`%s`,`Key`,`Data`,`ExpireDatetime`) VALUES(?,?,?,NULL) "
                    + "ON DUPLICATE KEY UPDATE `Data` = VALUES(`Data`), `ExpireDatetime` = VALUES(`ExpireDatetime`)";

    private static final String UPSERT_EXPIRE_SECONDS =
            "INSERT INTO `%s`(`%s`,`Key`,`Data`,`ExpireDatetime`) "
                    + "VALUES(?,?,?,DATE_ADD(NOW(), INTERVAL ? SECOND)) "
                    + "ON DUPLICATE KEY UPDATE `Data` = VALUES(`Data`), `ExpireDatetime` = VALUES(`ExpireDatetime`)";

    private static final String UPSERT_EXPIRE_AT =
            "INSERT INTO `%s`(`%s`,`Key`,`Data`,`ExpireDatetime`) "
                    + "VALUES(?,?,?,FROM_UNIXTIME(?)) "
                    + "ON DUPLICATE KEY UPDATE `Data` = VALUES(`Data`), `ExpireDatetime` = VALUES(`ExpireDatetime`)";

    /** 只有「行不存在」时才插入：影响行数 0 = 已经有了。 */
    private static final String INSERT_IF_ABSENT =
            "INSERT IGNORE INTO `%s`(`%s`,`Key`,`Data`,`ExpireDatetime`) "
                    + "VALUES(?,?,?,DATE_ADD(NOW(), INTERVAL ? SECOND))";

    private static final String DELETE =
            "DELETE FROM `%s` WHERE `%s` = ? AND `Key` = ?";

    private static final String DELETE_IN =
            "DELETE FROM `%s` WHERE `%s` = ? AND `Key` IN (%s)";

    private static final String UPDATE_EXPIRE =
            "UPDATE `%s` SET `ExpireDatetime` = DATE_ADD(NOW(), INTERVAL ? SECOND) "
                    + "WHERE `%s` = ? AND `Key` = ?";

    private static final RowMapper<KeyAndData> MAPPER = new RowMapper<KeyAndData>() {
        @Override
        public KeyAndData map(ResultSet rs) throws SQLException {
            String key = rs.getString("Key");
            Blob blob = rs.getBlob("Data");
            byte[] data = blob == null ? null : blob.getBytes(1, (int) blob.length());
            return new KeyAndData(key, data);
        }
    };

    private final String name;

    private final Jdbc jdbc;

    private final String tableName;

    private final String idColumnName;

    private final String selectSql;

    private final String selectInTemplate;

    private final String upsertSql;

    private final String upsertExpireSecondsSql;

    private final String upsertExpireAtSql;

    private final String insertIfAbsentSql;

    private final String deleteSql;

    private final String deleteInTemplate;

    private final String updateExpireSql;

    /**
     * @param name          存储名（日志与排查用）
     * @param dataSource    连接来源（高频给池，低频给 {@code DriverManagerDataSource}）
     * @param tableName     表名，例如 {@code OS_UserObjectStorage}
     * @param idColumnName  主键列名，例如 {@code UserId}；<b>必须是 bigint</b>（与 {@code id} 同宽）
     */
    public JdbcObjectStorage(String name, DataSource dataSource, String tableName, String idColumnName) {
        this.name = Objects.requireNonNull(name, "name");
        this.jdbc = new Jdbc(Objects.requireNonNull(dataSource, "dataSource"));
        this.tableName = Objects.requireNonNull(tableName, "tableName");
        this.idColumnName = Objects.requireNonNull(idColumnName, "idColumnName");
        this.selectSql = String.format(SELECT, tableName, idColumnName);
        this.selectInTemplate = String.format(SELECT_IN, tableName, idColumnName, "%s");
        this.upsertSql = String.format(UPSERT, tableName, idColumnName);
        this.upsertExpireSecondsSql = String.format(UPSERT_EXPIRE_SECONDS, tableName, idColumnName);
        this.upsertExpireAtSql = String.format(UPSERT_EXPIRE_AT, tableName, idColumnName);
        this.insertIfAbsentSql = String.format(INSERT_IF_ABSENT, tableName, idColumnName);
        this.deleteSql = String.format(DELETE, tableName, idColumnName);
        this.deleteInTemplate = String.format(DELETE_IN, tableName, idColumnName, "%s");
        this.updateExpireSql = String.format(UPDATE_EXPIRE, tableName, idColumnName);
    }

    /** 建表（幂等）。表已存在时什么也不做；失败抛 {@code DataAccessException}。 */
    public void createTableIfNotExists() {
        jdbc.update(String.format(CREATE_TABLE, tableName, idColumnName, idColumnName));
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public Object getObject(long id, String key) {
        return jdbc.queryOne(selectSql, MAPPER, id, key)
                .map(row -> ObjectSerializer.INSTANCE.deserialize(row.data))
                .orElse(null);
    }

    @Override
    public Map<String, Object> getObjectMap(long id, List<String> keyList) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        if (keyList == null || keyList.isEmpty()) {
            return result;
        }
        List<KeyAndData> rows = jdbc.query(
                selectInTemplate.replace("%s", placeholders(keyList.size())),
                MAPPER, mergeParams(id, keyList));
        for (KeyAndData row : rows) {
            Object value = ObjectSerializer.INSTANCE.deserialize(row.data);
            if (value != null) {
                result.put(row.key, value);
            }
        }
        return result;
    }

    @Override
    public void setObject(long id, String key, Object object) {
        jdbc.update(upsertSql, id, key, ObjectSerializer.INSTANCE.serialize(object));
    }

    @Override
    public void setObjects(long id, Map<String, Object> keyObjectMap) {
        if (keyObjectMap == null || keyObjectMap.isEmpty()) {
            return;
        }
        List<Object[]> params = new ArrayList<Object[]>(keyObjectMap.size());
        for (Map.Entry<String, Object> entry : keyObjectMap.entrySet()) {
            params.add(new Object[]{id, entry.getKey(), ObjectSerializer.INSTANCE.serialize(entry.getValue())});
        }
        jdbc.batch(upsertSql, params);
    }

    @Override
    public boolean setObjectIfNotExists(long id, String key, Object object, int seconds) {
        return jdbc.update(insertIfAbsentSql, id, key, ObjectSerializer.INSTANCE.serialize(object), seconds) > 0;
    }

    @Override
    public void setObjectAndExpireInSecond(long id, String key, Object object, int seconds) {
        jdbc.update(upsertExpireSecondsSql, id, key, ObjectSerializer.INSTANCE.serialize(object), seconds);
    }

    @Override
    public void setObjectAndExpireAtTimestamp(long id, String key, Object object, long timestamp) {
        jdbc.update(upsertExpireAtSql, id, key, ObjectSerializer.INSTANCE.serialize(object), timestamp / 1000L);
    }

    @Override
    public void setObjectExpireInSeconds(long id, String key, int seconds) {
        jdbc.update(updateExpireSql, seconds, id, key);
    }

    @Override
    public boolean deleteObject(long id, String key) {
        return jdbc.update(deleteSql, id, key) > 0;
    }

    @Override
    public boolean[] deleteObjects(long id, List<String> keyList) {
        boolean[] result = new boolean[keyList == null ? 0 : keyList.size()];
        if (keyList == null || keyList.isEmpty()) {
            return result;
        }
        int affected = jdbc.update(deleteInTemplate.replace("%s", placeholders(keyList.size())),
                mergeParams(id, keyList));
        // 一条语句只给总数，拿不到「逐 key 删没删掉」。这里如实返回「整批至少删掉一行」的语义，
        // 而不是假装每个 key 都知道 —— 假装会掩盖「key 写错」这种最常见的调用错误。
        Arrays.fill(result, affected > 0);
        return result;
    }

    private static String placeholders(int count) {
        StringBuilder sb = new StringBuilder(count * 2);
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('?');
        }
        return sb.toString();
    }

    private static Object[] mergeParams(long id, List<String> keyList) {
        Object[] params = new Object[keyList.size() + 1];
        params[0] = id;
        for (int i = 0; i < keyList.size(); i++) {
            params[i + 1] = keyList.get(i);
        }
        return params;
    }

    /** 一行 {@code (Key, Data)}；{@code data} 为 {@code null} 表示「已过期」。 */
    private static final class KeyAndData {

        final String key;

        final byte[] data;

        KeyAndData(String key, byte[] data) {
            this.key = key;
            this.data = data;
        }
    }
}
