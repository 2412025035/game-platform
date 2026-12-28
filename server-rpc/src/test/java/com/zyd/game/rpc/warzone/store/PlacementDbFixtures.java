package com.zyd.game.rpc.warzone.store;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;

import javax.sql.DataSource;

import com.zyd.game.misc.warzone.placement.GroupPlacement;
import com.zyd.game.misc.warzone.placement.PlacementPlan;
import com.zyd.game.misc.warzone.placement.PlacementSnapshot;

/**
 * 承载 / 租约真实库用例的共用夹具。
 *
 * <p><b>为什么单独一个类</b>：两张表（{@code cross_placement_*}、{@code cross_shard_lease}）
 * 的用例互相复用（发布守卫要造一条活租约、租约接管要先有方案），各写一份 plan 构造与清理，
 * 迟早一边改了列、另一边还在删旧表。清理必须按 purpose 删干净，否则下一个用例会读到上一轮的租约
 * —— 那会表现成「接管用例偶发失败」，很难指向真正原因。
 *
 * <p><b>purpose 必须唯一</b>：用 {@link #uniquePurpose(String)}，不要写死常量。
 */
final class PlacementDbFixtures {

    /** 用例内的统一「现在」：可预测，便于断言到期时刻。 */
    static final long NOW = 1_800_000_000_000L;

    /** 租约时长（1 分钟）。 */
    static final long TTL = 60_000L;

    private PlacementDbFixtures() {
    }

    private static final int MAX_PURPOSE_LENGTH = 32;

    static String uniquePurpose(String prefix) {
        String suffix = "_" + Long.toHexString(System.nanoTime());
        int maxPrefix = Math.max(0, MAX_PURPOSE_LENGTH - suffix.length());
        String truncated = prefix.length() > maxPrefix ? prefix.substring(0, maxPrefix) : prefix;
        return truncated + suffix;
    }

    static PlacementPlan plan(String purpose, long snapshotVersion, long policyVersion, List<GroupPlacement> groups,
                              PlacementSnapshot previous) {
        return PlacementPlan.rebuild(purpose, snapshotVersion, policyVersion, groups, previous);
    }

    static GroupPlacement group(int groupIndex, String ownerNodeId, long ownerEpoch) {
        return new GroupPlacement(groupIndex, ownerNodeId, ownerEpoch);
    }

    /** 按 purpose 删掉承载与租约的行（不含节点目录：节点 id 由各用例自己命名并单独删）。 */
    static void cleanUp(DataSource dataSource, String purpose) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            for (String table : List.of("cross_shard_lease", "cross_placement_group",
                    "cross_placement_publication", "cross_placement_revision")) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM " + table + " WHERE Purpose = ?")) {
                    statement.setString(1, purpose);
                    statement.executeUpdate();
                }
            }
        }
    }

    static void deleteNode(DataSource dataSource, String nodeId) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "DELETE FROM cross_node_registry WHERE NodeId = ?")) {
            statement.setString(1, nodeId);
            statement.executeUpdate();
        }
    }
}
