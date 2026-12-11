package com.zyd.game.crossserver;

import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import javax.sql.DataSource;

import org.junit.Assume;

import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZone;
import com.zyd.game.misc.warzone.WarZonePartitionCalculator;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.placement.AutoPlacementStrategy;
import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.CrossNodeRole;
import com.zyd.game.misc.warzone.placement.CrossNodeStatus;
import com.zyd.game.misc.warzone.placement.PlacementPlan;
import com.zyd.game.misc.warzone.placement.PlacementPolicy;
import com.zyd.game.misc.warzone.placement.PlacementPublishResult;
import com.zyd.game.misc.warzone.placement.PlacementSnapshot;
import com.zyd.game.misc.warzone.publish.PublishMode;
import com.zyd.game.misc.warzone.publish.PublishResult;
import com.zyd.game.misc.zone.ZoneDefinition;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.misc.zone.ZoneUnitDefinition;
import com.zyd.game.misc.zone.ZoneStatus;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.warzone.PlacementControlClient;
import com.zyd.game.rpc.warzone.PlacementControlService;
import com.zyd.game.rpc.warzone.PlacementQueryClient;
import com.zyd.game.rpc.warzone.PlacementQueryService;
import com.zyd.game.rpc.warzone.WarZoneQueryClient;
import com.zyd.game.rpc.warzone.WarZoneQueryService;
import com.zyd.game.rpc.warzone.publish.LeaseManager;
import com.zyd.game.rpc.warzone.publish.PlacementPublisher;
import com.zyd.game.rpc.warzone.store.JdbcCrossNodeStore;
import com.zyd.game.rpc.warzone.store.JdbcPlacementPolicyStore;
import com.zyd.game.rpc.warzone.store.JdbcPlacementStore;
import com.zyd.game.rpc.warzone.store.JdbcShardLeaseStore;
import com.zyd.game.rpc.warzone.store.JdbcWarZoneStore;

/**
 * 真实库端到端用例的<b>共用夹具</b>：建战区快照 → 节点进目录 → 发布承载方案（含对齐租约）
 * → 起控制面 gRPC → 清理。
 *
 * <p><b>为什么抽出来</b>：{@code CrossServerEndToEndDbTest}（同进程）与
 * {@code TwoProcessCrossServerTest}（多进程）用的是同一套数据准备。各写一份的表现是
 * 「一边改了清理逻辑、另一边留着上一轮的租约」，而那种失败看起来像「接管偶发失效」。
 *
 * <p><b>缺省跳过</b>：需要 {@code -Dwarzone.db.properties}（回退 {@code -Dplatform.db.properties}），
 * 库必须已建好战区四张表（{@code server-rpc} 的真库用例会自动补建）。
 *
 * <p><b>purpose / nodeId 必须唯一</b>：用 {@link #newPurpose} / {@link #newNodeId}，不要写死。
 */
final class CrossServerDbTestSupport {

    static final long BASIS_MS = 1_700_000_000_000L;

    static final long DAY_MS = 86_400_000L;

    static final String PERIOD_KEY = "2026-W50";

    private static final String PROPERTY_WARZONE = "warzone.db.properties";

    private static final String PROPERTY_LEGACY = "platform.db.properties";

    private static final String WARZONE_DATABASE = "platform_warzone";

    private static final List<String> REQUIRED_TABLES = List.of("warzone_rule", "warzone_publication",
            "cross_placement_revision", "cross_shard_lease");

    private CrossServerDbTestSupport() {
    }

    /**
     * 打开真实库；没有配置就整类跳过。
     *
     * @throws SQLException 连得上但建表缺失时抛（不是跳过：那种情况下用例应当红，并指名缺哪张表）
     */
    static DataSource open() throws SQLException {
        String path = System.getProperty(PROPERTY_WARZONE);
        if (path == null || path.isBlank()) {
            path = System.getProperty(PROPERTY_LEGACY);
        }
        Assume.assumeTrue("未提供 -D" + PROPERTY_WARZONE + "（或回退的 -D" + PROPERTY_LEGACY
                + "），跳过跨服端到端用例", path != null && !path.isBlank());
        Assume.assumeTrue("配置文件不存在：" + path, Files.isRegularFile(Path.of(path)));
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            properties.load(in);
        } catch (IOException e) {
            Assume.assumeNoException("读不了 properties：" + path, e);
            return null;
        }
        String driver = properties.getProperty("driver", "com.mysql.cj.jdbc.Driver").trim();
        if (!driver.isEmpty()) {
            try {
                Class.forName(driver);
            } catch (ClassNotFoundException e) {
                Assume.assumeNoException("JDBC 驱动不在 classpath（" + driver + "）", e);
                return null;
            }
        }
        String url = withDatabase(properties.getProperty("url"), WARZONE_DATABASE);
        String user = properties.getProperty("user");
        String password = properties.getProperty("password");
        List<String> missing = missingTables(url, user, password);
        if (!missing.isEmpty()) {
            throw new IllegalStateException("库 " + WARZONE_DATABASE + " 缺表 " + missing
                    + "：先跑一次 server-rpc 的真库用例（它会自动补建），或手工执行 "
                    + "game-platform/db/schema/10-platform_warzone.schema.sql");
        }
        return new DriverManagerSource(url, user, password);
    }

    /** 一套已经铺好的场景（两组 × 两服，默认每台 1 组 → 分到两台）。 */
    record Scenario(String purpose, long snapshotVersion, PlacementSnapshot placement, WarZoneSnapshot snapshot) {

        int groupOwnedBy(String nodeId) {
            return placement.placements().stream()
                    .filter(group -> group.ownerNodeId().equals(nodeId))
                    .findFirst().orElseThrow().groupIndex();
        }

        List<Integer> groupsOwnedBy(String nodeId) {
            return placement.placements().stream()
                    .filter(group -> group.ownerNodeId().equals(nodeId))
                    .map(group -> group.groupIndex())
                    .toList();
        }

        int memberZoneOf(int groupIndex) {
            for (WarZone warZone : snapshot.warZones()) {
                if (warZone.ref().groupIndex() == groupIndex) {
                    return warZone.zoneIds().get(0);
                }
            }
            throw new IllegalStateException("快照里没有第 " + groupIndex + " 组");
        }
    }

    /**
     * 铺好场景（每台最多 1 组）。
     *
     * @param nodes 节点目录存储（宿主注册用的是同一个 store）
     */
    static Scenario prepare(DataSource dataSource, JdbcCrossNodeStore nodes, String purpose,
                            NodeSpec first, NodeSpec second) throws SQLException {
        return prepare(dataSource, nodes, purpose, first, second, 1);
    }

    /**
     * 铺好场景，并指定「每台最多装几组」。
     *
     * <p>{@code maxGroupsPerNode=2} 时两组会被装到同一台（{@code CONTIGUOUS_PACK} 会尽量少拆），
     * 用来验证「切走一组不会连坐同机其它组」。
     */
    static Scenario prepare(DataSource dataSource, JdbcCrossNodeStore nodes, String purpose,
                            NodeSpec first, NodeSpec second, int maxGroupsPerNode) throws SQLException {
        return prepareWithRoles(dataSource, nodes, purpose, first, second, maxGroupsPerNode,
                CrossNodeRole.PRIMARY, CrossNodeRole.PRIMARY);
    }

    /**
     * 铺好场景，并把第二台登记为 {@code STANDBY}。
     *
     * <p><b>为什么要备机角色</b>：自动接管用例需要「一台主 + 一台只等着接管的备机」。
     * 承载铺排只挑 {@code PRIMARY}（{@code ShardPlacementCalculator} 的候选集就是这么筛的），
     * 于是两组都落在第一台上，备机装 0 组 —— 这正是生产上 {@code cross-core-1 [PRIMARY]} /
     * {@code cross-core-2 [STANDBY]} 的形态。
     */
    static Scenario prepareWithStandby(DataSource dataSource, JdbcCrossNodeStore nodes, String purpose,
                                       NodeSpec primary, NodeSpec standby, int maxGroupsPerNode)
            throws SQLException {
        return prepareWithRoles(dataSource, nodes, purpose, primary, standby, maxGroupsPerNode,
                CrossNodeRole.PRIMARY, CrossNodeRole.STANDBY);
    }

    private static Scenario prepareWithRoles(DataSource dataSource, JdbcCrossNodeStore nodes, String purpose,
                                             NodeSpec first, NodeSpec second, int maxGroupsPerNode,
                                             CrossNodeRole firstRole, CrossNodeRole secondRole)
            throws SQLException {
        ZoneDirectorySnapshot directory = directoryOfZones(1, 2, 3, 4);
        PartitionPlan partition = WarZonePartitionCalculator.plan(
                new WarZoneRule.ExplicitList(purpose, PERIOD_KEY, 1L, List.of(List.of(1, 2), List.of(3, 4))),
                directory, BASIS_MS + 100L);
        PublishResult published = new JdbcWarZoneStore(dataSource, () -> BASIS_MS + 200L)
                .append(purpose, partition, BASIS_MS, BASIS_MS + 7 * DAY_MS, 0L, "e2e", PublishMode.NORMAL);
        if (!published.published()) {
            throw new IllegalStateException("内层快照发布失败：" + published.reason());
        }
        WarZoneSnapshot snapshot = new JdbcWarZoneStore(dataSource, () -> BASIS_MS + 300L).latest(purpose)
                .orElseThrow();
        registerNode(nodes, first, purpose, firstRole);
        registerNode(nodes, second, purpose, secondRole);
        JdbcPlacementPolicyStore policies = new JdbcPlacementPolicyStore(dataSource);
        policies.save(new PlacementPolicy(purpose, 1L, "default", "",
                AutoPlacementStrategy.CONTIGUOUS_PACK, 0, maxGroupsPerNode, false, List.of()), "e2e",
                BASIS_MS + 400L);
        JdbcPlacementStore placementStore = new JdbcPlacementStore(dataSource, () -> BASIS_MS + 500L);
        PlacementPublisher publisher = new PlacementPublisher(placementStore, placementStore, policies, nodes,
                new JdbcShardLeaseStore(dataSource), 60_000L);
        PlacementPlan plan = publisher.preview(snapshot);
        PlacementPublishResult result = publisher.publish(plan, 0L, "e2e", false);
        if (!result.published()) {
            throw new IllegalStateException("承载方案发布失败：" + result.reason());
        }
        PlacementSnapshot placement = placementStore.latest(purpose, snapshot.snapshotVersion()).orElseThrow();
        return new Scenario(purpose, snapshot.snapshotVersion(), placement, snapshot);
    }

    /** 一台节点的注册身份（端口要提前定好：方案发布前节点必须在目录里）。 */
    record NodeSpec(String nodeId, String host, int port) {
    }

    private static void registerNode(JdbcCrossNodeStore nodes, NodeSpec spec, String purpose,
                                     CrossNodeRole role) {
        nodes.registerOrHeartbeat(new CrossNodeInfo(spec.nodeId(), role, CrossNodeStatus.UP,
                Set.of("default"), Set.of(purpose), 1, spec.host(), spec.port(), 1L), BASIS_MS + 450L);
    }

    /** 起真实控制面（查询 + 控制三个 service 绑一个端口）。 */
    static RpcServer controlPlane(DataSource dataSource) {
        JdbcPlacementStore placementStore = new JdbcPlacementStore(dataSource);
        JdbcCrossNodeStore nodes = new JdbcCrossNodeStore(dataSource);
        JdbcWarZoneStore warZoneStore = new JdbcWarZoneStore(dataSource);
        JdbcPlacementPolicyStore policies = new JdbcPlacementPolicyStore(dataSource);
        JdbcShardLeaseStore leaseStore = new JdbcShardLeaseStore(dataSource);
        PlacementPublisher publisher = new PlacementPublisher(placementStore, placementStore, policies, nodes,
                leaseStore, 60_000L);
        LeaseManager leases = new LeaseManager(leaseStore, policies, nodes, 60_000L);
        return RpcServer.start(0,
                new PlacementQueryService(placementStore, warZoneStore).bind(),
                new WarZoneQueryService(warZoneStore).bind(),
                new PlacementControlService(placementStore, publisher, leases, nodes,
                        System::currentTimeMillis).bind());
    }

    static PlacementControlClient control(String host, int port) {
        return PlacementControlClient.connect(host, port, 5_000L);
    }

    static PlacementQueryClient query(String host, int port) {
        return PlacementQueryClient.connect(host, port, 5_000L);
    }

    static WarZoneQueryClient warZoneQuery(String host, int port) {
        return WarZoneQueryClient.connect(host, port, 5_000L);
    }

    static void cleanUp(DataSource dataSource, List<String> purposes, List<String> nodeIds) throws SQLException {
        for (String purpose : purposes) {
            try (Connection connection = dataSource.getConnection()) {
                for (String table : List.of("cross_shard_lease", "cross_placement_group",
                        "cross_placement_publication", "cross_placement_revision", "cross_placement_policy",
                        "warzone_publication_zone", "warzone_publication_resource", "warzone_publication",
                        "warzone_revision")) {
                    try (PreparedStatement statement = connection.prepareStatement(
                            "DELETE FROM " + table + " WHERE Purpose = ?")) {
                        statement.setString(1, purpose);
                        statement.executeUpdate();
                    }
                }
            }
        }
        for (String nodeId : nodeIds) {
            try (Connection connection = dataSource.getConnection();
                 PreparedStatement statement = connection.prepareStatement(
                         "DELETE FROM cross_node_registry WHERE NodeId = ?")) {
                statement.setString(1, nodeId);
                statement.executeUpdate();
            }
        }
    }

    static String newPurpose() {
        return "e2e" + Long.toHexString(System.nanoTime());
    }

    static String newNodeId(String prefix) {
        return prefix + "-" + Long.toHexString(System.nanoTime());
    }

    static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static ZoneDirectorySnapshot directoryOfZones(int... zoneIds) {
        List<ZoneDefinition> zones = new ArrayList<>();
        List<ZoneUnitDefinition> resources = new ArrayList<>();
        for (int zoneId : zoneIds) {
            zones.add(new ZoneDefinition(zoneId, "zone-" + zoneId, BASIS_MS, ZoneStatus.OPEN, zoneId, null));
            resources.add(new ZoneUnitDefinition(zoneId, List.of(zoneId)));
        }
        return new ZoneDirectorySnapshot(1L, BASIS_MS, zones, resources);
    }

    private static List<String> missingTables(String url, String user, String password) throws SQLException {
        List<String> missing = new ArrayList<>();
        try (Connection connection = DriverManager.getConnection(url, user, password);
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?")) {
            for (String table : REQUIRED_TABLES) {
                statement.setString(1, databaseOf(url));
                statement.setString(2, table);
                try (ResultSet rs = statement.executeQuery()) {
                    if (!rs.next() || rs.getInt(1) == 0) {
                        missing.add(table);
                    }
                }
            }
        }
        return missing;
    }

    static String withDatabase(String url, String database) {
        int query = url.indexOf('?');
        String base = query < 0 ? url : url.substring(0, query);
        String suffix = query < 0 ? "" : url.substring(query);
        int scheme = base.indexOf("//");
        int slash = base.indexOf('/', scheme < 0 ? 0 : scheme + 2);
        return (slash < 0 ? base + "/" : base.substring(0, slash + 1)) + database + suffix;
    }

    static String databaseOf(String url) {
        int query = url.indexOf('?');
        String base = query < 0 ? url : url.substring(0, query);
        int scheme = base.indexOf("//");
        int slash = base.indexOf('/', scheme < 0 ? 0 : scheme + 2);
        return slash < 0 ? "" : base.substring(slash + 1);
    }

    /** 最简 DataSource：每次 {@code getConnection} 都新建（用例量小，不需要池）。 */
    private static final class DriverManagerSource implements DataSource {

        private final String url;

        private final String user;

        private final String password;

        private DriverManagerSource(String url, String user, String password) {
            this.url = url;
            this.user = user;
            this.password = password;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, user, password);
        }

        @Override
        public Connection getConnection(String username, String passwd) throws SQLException {
            return DriverManager.getConnection(url, username, passwd);
        }

        @Override
        public java.io.PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(java.io.PrintWriter out) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void setLoginTimeout(int seconds) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public java.util.logging.Logger getParentLogger() {
            return java.util.logging.Logger.getLogger("test");
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("不是包装类");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }

    /** 场景里用到的最小端口/主机信息（日志与报错用）。 */
    static Map<String, String> describe(NodeSpec spec) {
        return Map.of("nodeId", spec.nodeId(), "host", spec.host(), "port", Integer.toString(spec.port()));
    }
}
