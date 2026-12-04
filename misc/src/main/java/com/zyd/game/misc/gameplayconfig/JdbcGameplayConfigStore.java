package com.zyd.game.misc.gameplayconfig;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import com.zyd.game.jdbc.Jdbc;

/**
 * {@link GameplayConfigStore} 的 JDBC 实现：读 {@code platform_config} 库的两张表
 * （结构见 {@code db/schema/11-platform_config.schema.sql}）。
 *
 * <p><b>为什么不做缓存</b>：缓存要回答「什么时候失效」，而这里恰好有一个精确判据 ——
 * 版本号。做在本层会让「谁负责刷新」变成两个答案（本层的定时刷新与消费方的登录比对），
 * 最终出现「本层缓存是新的、消费方还是旧的」。所以本层每次直读库；要缓存由消费方决定，
 * 且它必须按 {@code version} 做键。
 *
 * <p><b>为什么每条查询都是单语句、不开事务</b>：读版本与读内容各自是一条 {@code SELECT}。
 * 需要「版本与内容一致」的调用方应先用 {@link #version(String)} 拿版本，再用
 * {@link #content(String, long)} 按那个版本读 —— 两次读之间即使发生发布，读到的也是
 * <b>那个版本</b>的完整内容（旧版本的行不会被删，见建表注释）。
 *
 * <p><b>并发</b>：{@link Jdbc} 无状态（连接由 {@code DataSource} 给），本类也无可变状态，可共享。
 */
public final class JdbcGameplayConfigStore implements GameplayConfigStore {

    private static final String SELECT_VERSIONS =
            "SELECT Family, Version, Digest, RowCount, Operator, DiffSummary, PublishedAtMs"
                    + " FROM gameplay_config_version ORDER BY Family";

    private static final String SELECT_VERSION =
            "SELECT Family, Version, Digest, RowCount, Operator, DiffSummary, PublishedAtMs"
                    + " FROM gameplay_config_version WHERE Family = ?";

    private static final String SELECT_CONTENT =
            "SELECT ConfigKey, Value FROM gameplay_config WHERE Family = ? AND Version = ?"
                    + " ORDER BY ConfigKey";

    private static final String SELECT_CURRENT_VERSION =
            "SELECT Version FROM gameplay_config_version WHERE Family = ?";

    private final Jdbc jdbc;

    public JdbcGameplayConfigStore(Jdbc jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<GameplayConfigVersion> versions() {
        return jdbc.query(SELECT_VERSIONS, JdbcGameplayConfigStore::toVersion);
    }

    @Override
    public Optional<GameplayConfigVersion> version(String family) {
        return jdbc.queryOne(SELECT_VERSION, JdbcGameplayConfigStore::toVersion, family);
    }

    @Override
    public Map<String, String> content(String family, long version) {
        List<Map.Entry<String, String>> rows = jdbc.query(SELECT_CONTENT,
                resultSet -> Map.entry(resultSet.getString(1), resultSet.getString(2)),
                family, version);
        Map<String, String> content = new LinkedHashMap<String, String>(rows.size() * 2);
        for (Map.Entry<String, String> row : rows) {
            content.put(row.getKey(), row.getValue());
        }
        return Collections.unmodifiableMap(content);
    }

    @Override
    public Map<String, String> currentContent(String family) {
        OptionalLong version = jdbc.queryLong(SELECT_CURRENT_VERSION, family);
        if (version.isEmpty() || version.getAsLong() <= 0) {
            return Map.of();
        }
        return content(family, version.getAsLong());
    }

    private static GameplayConfigVersion toVersion(ResultSet resultSet) throws SQLException {
        return new GameplayConfigVersion(
                resultSet.getString(1),
                resultSet.getLong(2),
                resultSet.getString(3),
                resultSet.getInt(4),
                resultSet.getString(5),
                resultSet.getString(6),
                resultSet.getLong(7));
    }
}
