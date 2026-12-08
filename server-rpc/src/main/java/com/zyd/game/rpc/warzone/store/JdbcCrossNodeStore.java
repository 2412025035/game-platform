package com.zyd.game.rpc.warzone.store;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import javax.sql.DataSource;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.CrossNodeRole;
import com.zyd.game.misc.warzone.placement.CrossNodeStatus;
import com.zyd.game.misc.warzone.placement.NodeDirectory;

/**
 * 用 JDBC 实现的 {@link CrossNodeStore}（表 {@code cross_node_registry}）。
 *
 * <p><b>为什么注册用 upsert 而不是「先查再插」</b>：心跳是周期动作、可能并发；
 * 先查再插在并发下会撞主键，而撞主键的报告看起来像「配置错了」。
 * upsert 一步完成，且 {@code Generation = GREATEST(Generation, VALUES(Generation))} 保证代次只前进。
 *
 * <p><b>并发</b>：无状态，可多线程共享。
 */
public final class JdbcCrossNodeStore implements CrossNodeStore {

    private static final String COLUMNS = "NodeId, Role, Status, NodePools, EnabledPurposes, Weight, Host, Port, "
            + "Generation, HeartbeatAtMs";

    private static final String SQL_ALL = "SELECT " + COLUMNS + " FROM cross_node_registry ORDER BY NodeId";

    private static final String SQL_ONE = "SELECT " + COLUMNS + " FROM cross_node_registry WHERE NodeId = ?";

    private static final String SQL_UPSERT =
            "INSERT INTO cross_node_registry(NodeId, Role, Status, NodePools, EnabledPurposes, Weight, Host, Port, "
                    + "Generation, HeartbeatAtMs, UpdatedAtMs) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE Role = VALUES(Role), Status = VALUES(Status), "
                    + "NodePools = VALUES(NodePools), EnabledPurposes = VALUES(EnabledPurposes), "
                    + "Weight = VALUES(Weight), Host = VALUES(Host), Port = VALUES(Port), "
                    + "Generation = GREATEST(Generation, VALUES(Generation)), "
                    + "HeartbeatAtMs = VALUES(HeartbeatAtMs), UpdatedAtMs = VALUES(UpdatedAtMs)";

    private final Jdbc jdbc;

    public JdbcCrossNodeStore(DataSource dataSource) {
        this.jdbc = new Jdbc(Objects.requireNonNull(dataSource, "dataSource"));
    }

    @Override
    public NodeDirectory directory() {
        List<CrossNodeInfo> nodes = jdbc.query(SQL_ALL, JdbcCrossNodeStore::mapRow);
        return new NodeDirectory(nodes);
    }

    @Override
    public Optional<CrossNodeInfo> node(String nodeId) {
        Objects.requireNonNull(nodeId, "nodeId");
        return jdbc.queryOne(SQL_ONE, JdbcCrossNodeStore::mapRow, nodeId);
    }

    @Override
    public CrossNodeInfo registerOrHeartbeat(CrossNodeInfo node, long nowMs) {
        Objects.requireNonNull(node, "node");
        jdbc.update(SQL_UPSERT, node.nodeId(), node.role().name(), node.status().name(),
                csv(node.nodePools()), csv(node.enabledPurposes()), node.weight(), node.host(), node.port(),
                node.generation(), nowMs, nowMs);
        return node(node.nodeId()).orElseThrow(() -> new IllegalStateException(
                "注册后读不到节点 " + node.nodeId() + "（同库同事务外读，表可能被别的连接改了）"));
    }

    private static String csv(Set<String> values) {
        return String.join(",", new LinkedHashSet<>(values));
    }

    private static List<String> split(String raw) {
        List<String> values = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return values;
        }
        for (String token : raw.split(",")) {
            String value = token.trim();
            if (!value.isEmpty()) {
                values.add(value);
            }
        }
        return values;
    }

    private static CrossNodeInfo mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new CrossNodeInfo(
                rs.getString("NodeId"),
                CrossNodeRole.valueOf(rs.getString("Role").trim()),
                CrossNodeStatus.valueOf(rs.getString("Status").trim()),
                Set.copyOf(split(rs.getString("NodePools"))),
                Set.copyOf(split(rs.getString("EnabledPurposes"))),
                rs.getInt("Weight"),
                rs.getString("Host"),
                rs.getInt("Port"),
                rs.getLong("Generation"));
    }
}
