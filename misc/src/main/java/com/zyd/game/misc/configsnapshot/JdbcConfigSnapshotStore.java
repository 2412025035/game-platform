package com.zyd.game.misc.configsnapshot;

import com.zyd.game.jdbc.Jdbc;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

/**
 * {@link ConfigSnapshotStore} 的 JDBC 实现：读写 {@code platform_config.config_snapshot}
 * （结构见 {@code db/schema/11-platform_config.schema.sql}）。
 *
 * <h2>生效切换只有一条 SQL</h2>
 * <pre>
 * UPDATE config_snapshot SET IsActive = (SnapshotId = ?) WHERE Env = ?
 * </pre>
 * 一条语句同时完成「把目标置 1、把同环境其它行置 0」。这比「先清空再置 1」可靠：
 * 后者在两步之间没有生效版本，而这期间重启的游戏服会读不到配置。
 *
 * <h2>为什么先查存在性再改</h2>
 * 上面那条 UPDATE 在「目标不存在」时也返回 0 行，无法与「目标本来就是生效版本」区分。
 * 先 {@link #bySnapshotId} 判存在，再切指针；两次查询之间的并发上传只会让结论更保守
 * （先看到存在、随后被别人覆盖——那本来就该以后到者为准）。
 *
 * <h2>为什么不去重 {@code Content}</h2>
 * 主键是 {@code (Env, SnapshotId)}，而 {@code SnapshotId} 就是内容哈希 —— 同一主键的行内容必然相同。
 * 所以重复上传走 {@code ON DUPLICATE KEY UPDATE} 只更新审计字段，不重写大字段。
 *
 * <p><b>并发</b>：{@link Jdbc} 无状态；本类只持不可变字段，可共享。
 */
public final class JdbcConfigSnapshotStore implements ConfigSnapshotStore {

    private static final String SELECT_ACTIVE =
            "SELECT Env, SnapshotId, Content, Bytes, Operator, Reason, CreatedAtMs, IsActive"
                    + " FROM config_snapshot WHERE Env = ? AND IsActive = 1"
                    + " ORDER BY CreatedAtMs DESC LIMIT 1";

    private static final String SELECT_BY_ID =
            "SELECT Env, SnapshotId, Content, Bytes, Operator, Reason, CreatedAtMs, IsActive"
                    + " FROM config_snapshot WHERE Env = ? AND SnapshotId = ?";

    private static final String INSERT =
            "INSERT INTO config_snapshot (Env, SnapshotId, Content, Bytes, Operator, Reason,"
                    + " CreatedAtMs, IsActive) VALUES (?, ?, ?, ?, ?, ?, ?, 0)"
                    + " ON DUPLICATE KEY UPDATE Operator = VALUES(Operator), Reason = VALUES(Reason)";

    private static final String ACTIVATE =
            "UPDATE config_snapshot SET IsActive = (SnapshotId = ?) WHERE Env = ?";

    private final Jdbc jdbc;

    public JdbcConfigSnapshotStore(Jdbc jdbc) {
        if (jdbc == null) {
            throw new IllegalArgumentException("jdbc 不能是 null");
        }
        this.jdbc = jdbc;
    }

    @Override
    public Optional<ConfigSnapshot> active(String env) {
        requireEnv(env);
        return jdbc.queryOne(SELECT_ACTIVE, JdbcConfigSnapshotStore::map, env);
    }

    @Override
    public Optional<ConfigSnapshot> bySnapshotId(String env, String snapshotId) {
        requireEnv(env);
        if (snapshotId == null || snapshotId.isBlank()) {
            throw new IllegalArgumentException("snapshotId 不能为空");
        }
        return jdbc.queryOne(SELECT_BY_ID, JdbcConfigSnapshotStore::map, env, snapshotId);
    }

    @Override
    public void save(String env, String snapshotId, byte[] content, String operator, String reason,
                     long createdAtMs) {
        requireEnv(env);
        if (content == null || content.length == 0) {
            throw new IllegalArgumentException("快照内容不能为空：" + snapshotId);
        }
        // 构造一次记录把参数校验集中在一处（同样的规则对所有实现生效）。
        new ConfigSnapshot(env, snapshotId, content, content.length, operator,
                reason == null ? "" : reason, createdAtMs, false);
        jdbc.update(INSERT, env, snapshotId, content, content.length, operator,
                reason == null ? "" : reason, createdAtMs);
    }

    @Override
    public boolean activate(String env, String snapshotId) {
        requireEnv(env);
        if (bySnapshotId(env, snapshotId).isEmpty()) {
            return false;
        }
        jdbc.update(ACTIVATE, snapshotId, env);
        return true;
    }

    private static void requireEnv(String env) {
        if (env == null || env.isBlank()) {
            throw new IllegalArgumentException("环境名不能为空（不提供「读所有环境」）");
        }
    }

    private static ConfigSnapshot map(ResultSet rs) throws SQLException {
        byte[] content = rs.getBytes("Content");
        return new ConfigSnapshot(
                rs.getString("Env"),
                rs.getString("SnapshotId"),
                content == null ? new byte[0] : content,
                rs.getInt("Bytes"),
                rs.getString("Operator"),
                rs.getString("Reason"),
                rs.getLong("CreatedAtMs"),
                rs.getInt("IsActive") == 1);
    }
}
