package com.zyd.game.rpc.warzone.store;

import java.util.Objects;
import java.util.Optional;

import javax.sql.DataSource;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.warzone.placement.AutoPlacementStrategy;
import com.zyd.game.misc.warzone.placement.PlacementPolicy;

/**
 * 用 JDBC 实现的 {@link PlacementPolicyStore}（表 {@code cross_placement_policy}）。
 *
 * <p><b>读不到策略时返回空，不返回默认策略</b>：默认值会让「还没安排」看起来像「安排好了」。
 *
 * <p><b>并发</b>：无状态，可多线程共享。
 */
public final class JdbcPlacementPolicyStore implements PlacementPolicyStore {

    private static final String SQL =
            "SELECT PolicyVersion, NodePool, StandbyPool, AutoStrategy, MaxZonesPerNode, MaxGroupsPerNode, "
                    + "StickyPrev, PinOverrides FROM cross_placement_policy WHERE Purpose = ?";

    private static final String SQL_UPSERT =
            "INSERT INTO cross_placement_policy(Purpose, PolicyVersion, NodePool, StandbyPool, AutoStrategy, "
                    + "MaxZonesPerNode, MaxGroupsPerNode, StickyPrev, PinOverrides, UpdatedBy, UpdatedAtMs) "
                    + "VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE PolicyVersion = VALUES(PolicyVersion), NodePool = VALUES(NodePool), "
                    + "StandbyPool = VALUES(StandbyPool), AutoStrategy = VALUES(AutoStrategy), "
                    + "MaxZonesPerNode = VALUES(MaxZonesPerNode), MaxGroupsPerNode = VALUES(MaxGroupsPerNode), "
                    + "StickyPrev = VALUES(StickyPrev), PinOverrides = VALUES(PinOverrides), "
                    + "UpdatedBy = VALUES(UpdatedBy), UpdatedAtMs = VALUES(UpdatedAtMs)";

    private final Jdbc jdbc;

    public JdbcPlacementPolicyStore(DataSource dataSource) {
        this.jdbc = new Jdbc(Objects.requireNonNull(dataSource, "dataSource"));
    }

    @Override
    public Optional<PlacementPolicy> policy(String purpose) {
        Objects.requireNonNull(purpose, "purpose");
        return jdbc.queryOne(SQL, rs -> new PlacementPolicy(
                purpose,
                rs.getLong("PolicyVersion"),
                blankToEmpty(rs.getString("NodePool")),
                blankToEmpty(rs.getString("StandbyPool")),
                AutoPlacementStrategy.valueOf(rs.getString("AutoStrategy").trim()),
                rs.getInt("MaxZonesPerNode"),
                rs.getInt("MaxGroupsPerNode"),
                rs.getInt("StickyPrev") != 0,
                PinOverridesText.parse(rs.getString("PinOverrides"))), purpose);
    }

    @Override
    public void save(PlacementPolicy policy, String operator, long nowMs) {
        Objects.requireNonNull(policy, "policy");
        jdbc.update(SQL_UPSERT, policy.purpose(), policy.policyVersion(), policy.nodePool(), policy.standbyPool(),
                policy.autoStrategy().name(), policy.maxZonesPerNode(), policy.maxGroupsPerNode(),
                policy.stickyToPreviousPeriod() ? 1 : 0, PinOverridesText.format(policy.pinOverrides()),
                operator == null ? "" : operator, nowMs);
    }

    private static String blankToEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
