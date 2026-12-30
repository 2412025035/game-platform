package com.zyd.game.loginserver.zone;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.testsupport.LoginFixtureDatabase;
import com.zyd.game.misc.zone.ZoneDirectoryException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 合服路由在<b>真实资源库表结构</b>上的完整行为：
 * 用 {@code platform_test_login} 夹具库写入确定的区服/单元/节点/合服记录，
 * 覆盖老区重定向、合服后已从 zoneconfig 消失的老区、多级单元链、记录时间顺序覆盖、
 * 脏 id 列表、缺少 peer、非法目标/老区号与单元环。
 *
 * <p>不依赖部署方 {@code resource} 库里的具体区服数据，因此默认全量回归不会跳过。
 * 夹具库的建库/脚本执行统一走 {@link LoginFixtureDatabase}。
 */
class ResourceZoneLoaderMergeRealDbTest {

    private static Jdbc jdbc;
    private static ResourceZoneLoader loader;

    @BeforeAll
    static void setUp() {
        LoginFixtureDatabase.ConnectionInfo info = LoginFixtureDatabase.loadFromSystemProperties();
        LoginFixtureDatabase.prepare(info);
        String url = info.fixtureUrl();
        if (url.startsWith("jdbc:mysql:") && !url.contains("permitMysqlScheme")) {
            url = url + (url.contains("?") ? "&" : "?") + "permitMysqlScheme=true";
        }
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, info.user(), info.password());
        jdbc = new Jdbc(dataSource);
        loader = new ResourceZoneLoader(dataSource);
    }

    @BeforeEach
    void cleanBefore() {
        cleanMergeTestRows();
    }

    @AfterEach
    void cleanAfter() {
        cleanMergeTestRows();
    }

    private static void cleanMergeTestRows() {
        jdbc.update("DELETE FROM zonemergerecord WHERE TaskIdentifier LIKE 'merge-test-%'");
        jdbc.update("DELETE FROM zoneconfig WHERE ZoneId >= 900");
        jdbc.update("DELETE FROM zoneunit WHERE ZoneUnitId >= 900");
        jdbc.update("DELETE FROM nodeconfig WHERE NodeId >= 900");
    }

    private static void insertNode(int nodeId, String tcp, String peer) {
        jdbc.update("INSERT INTO nodeconfig (NodeId, TcpHostPort, PeerHostPort, Description) VALUES (?,?,?,?)",
                nodeId, tcp, peer, "merge fixture node " + nodeId);
    }

    private static void insertUnit(int unitId, int nodeId) {
        jdbc.update("INSERT INTO zoneunit (ZoneUnitId, NodeId, ZoneDbName, RedisNodeNames, Description)"
                + " VALUES (?,?,?,?,?)", unitId, nodeId, "zone", "session", "merge fixture unit " + unitId);
    }

    private static void insertZone(int zoneId, String name, int unitId, boolean using) {
        jdbc.update("INSERT INTO zoneconfig (ZoneId, Name, ZoneDisplayId, ZoneUnitId, OpenDateTime, IsUsing,"
                        + " EnableLimitRegister, CurRegisterCount, CurRechargeUserCount, CurAllRechargeUserCount,"
                        + " MaxRegisterCount, MaxOnlineCount, DisplayStartDateTime, DisplayEndDateTime,"
                        + " RunStartDateTime, RunEndDateTime, StateExpression, MarkExpression, Tags, BatchId,"
                        + " UserDbAlias) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                zoneId, name, zoneId, unitId, "2020-01-01 00:00:00", using ? 1 : 0,
                0, 0, 0, 0, 1_000_000, 100_000,
                "2020-01-01 00:00:00", "2099-12-31 23:59:59",
                "2020-01-01 00:00:00", "2099-12-31 23:59:59",
                "", "", "", 0, null);
    }

    private static void insertMerge(String task, String recordDateTime, String fromUnitIds,
                                    int toUnitId, String fromZoneIds) {
        jdbc.update("INSERT INTO zonemergerecord (TaskIdentifier, RecordDateTime, FromZoneRIds, ToZoneRId,"
                        + " ToZoneIds, FromZoneIds, EnableActivity) VALUES (?,?,?,?,?,?,?)",
                task, recordDateTime, fromUnitIds, toUnitId, "", fromZoneIds, 1);
    }

    private static LoginProperties.Zone findZone(LoadedZones snapshot, int zoneId) {
        return snapshot.zones().stream().filter(zone -> zone.zoneId() == zoneId).findFirst().orElseThrow();
    }

    private static ZoneRoute requireRoute(LoadedZones snapshot, int zoneId) {
        Optional<ZoneRoute> route = snapshot.route(zoneId);
        assertTrue(route.isPresent(), "缺少区服路由：" + zoneId);
        return route.get();
    }

    @Test
    void mergedAwayZoneStillRoutesToTargetUnitAndPeer() {
        insertNode(901, "host901:1901", "peer901:2901");
        insertUnit(901, 901);
        // 老区仍在 zoneconfig 中被停用，并指向它自己的旧单元 601；合服记录必须把路由覆盖到 901。
        insertZone(911, "old-911", 601, false);
        insertMerge("merge-test-old-zone", "2026-01-01 00:00:00", "", 901, "911");

        LoadedZones snapshot = loader.loadSnapshot(System.currentTimeMillis());

        ZoneRoute route = requireRoute(snapshot, 911);
        assertEquals(901, route.zoneUnitId());
        assertEquals("peer901:2901", route.peer());
        assertFalse(route.peerMissing());
        assertFalse(findZone(snapshot, 911).open(), "停用的老区不可直接登录，但应保留合服路由");

        ZoneRoute untouched = requireRoute(snapshot, 101);
        assertEquals(101, untouched.zoneUnitId());
        assertEquals("127.0.0.1:61245", untouched.peer());
    }

    @Test
    void mergeRouteForOldZoneRemovedFromZoneConfig() {
        insertNode(901, "host901:1901", "peer901:2901");
        insertUnit(901, 901);
        insertMerge("merge-test-removed-zone", "2026-01-01 00:00:00", "", 901, "912");

        ZoneRoute route = requireRoute(loader.loadSnapshot(System.currentTimeMillis()), 912);

        assertEquals(901, route.zoneUnitId());
        assertEquals("peer901:2901", route.peer());
    }

    @Test
    void multiLevelMergeChainResolvesToFinalUnitAndPeer() {
        insertNode(921, "host921:1921", "peer921:2921");
        insertNode(922, "host922:1922", "peer922:2922");
        insertNode(923, "host923:1923", "peer923:2923");
        insertUnit(921, 921);
        insertUnit(922, 922);
        insertUnit(923, 923);
        insertMerge("merge-test-chain-1", "2026-01-01 00:00:00", "921", 922, "931");
        insertMerge("merge-test-chain-2", "2026-02-01 00:00:00", "922", 923, "932");

        LoadedZones snapshot = loader.loadSnapshot(System.currentTimeMillis());

        for (int oldZone : new int[]{931, 932}) {
            ZoneRoute route = requireRoute(snapshot, oldZone);
            assertEquals(923, route.zoneUnitId(), "老区 " + oldZone + " 应沿单元链落到最终单元");
            assertEquals("peer923:2923", route.peer(), "老区 " + oldZone);
        }
    }

    @Test
    void recordOrderByRecordDateTimeDeterminesWinner() {
        insertNode(941, "host941:1941", "peer941:2941");
        insertNode(942, "host942:1942", "peer942:2942");
        insertUnit(941, 941);
        insertUnit(942, 942);
        // 故意乱序插入，证明 ORDER BY RecordDateTime ASC 决定覆盖顺序。
        insertMerge("merge-test-order-later", "2026-02-01 00:00:00", "", 942, "951");
        insertMerge("merge-test-order-earlier", "2026-01-01 00:00:00", "", 941, "951");

        ZoneRoute route = requireRoute(loader.loadSnapshot(System.currentTimeMillis()), 951);

        assertEquals(942, route.zoneUnitId());
        assertEquals("peer942:2942", route.peer());
    }

    @Test
    void dirtyIdListSkipsInvalidItemsInsteadOfFailing() {
        insertNode(901, "host901:1901", "peer901:2901");
        insertUnit(901, 901);
        insertMerge("merge-test-dirty", "2026-01-01 00:00:00", "921, x, , 922", 901, "951, abc, , 952");

        LoadedZones snapshot = loader.loadSnapshot(System.currentTimeMillis());

        for (int oldZone : new int[]{951, 952}) {
            ZoneRoute route = requireRoute(snapshot, oldZone);
            assertEquals(901, route.zoneUnitId(), "老区 " + oldZone);
            assertEquals("peer901:2901", route.peer(), "老区 " + oldZone);
        }
    }

    @Test
    void missingPeerForMergedTargetIsExplicitlyUnavailable() {
        insertNode(961, "host961:1961", "");
        insertUnit(961, 961);
        insertMerge("merge-test-missing-peer", "2026-01-01 00:00:00", "", 961, "971");

        ZoneRoute route = requireRoute(loader.loadSnapshot(System.currentTimeMillis()), 971);

        assertEquals(961, route.zoneUnitId());
        assertTrue(route.peerMissing(), "目标单元没有 PeerHostPort 时必须显式标记不可用");
        assertEquals("", route.peer());
    }

    @Test
    void invalidTargetUnitFailsSnapshotLoad() {
        insertMerge("merge-test-invalid-unit", "2026-01-01 00:00:00", "", 0, "995");

        assertThrows(ZoneDirectoryException.class, () -> loader.loadSnapshot(System.currentTimeMillis()));
    }

    @Test
    void invalidOldZoneIdFailsSnapshotLoad() {
        insertNode(901, "host901:1901", "peer901:2901");
        insertUnit(901, 901);
        insertMerge("merge-test-invalid-zone", "2026-01-01 00:00:00", "", 901, "0");

        assertThrows(ZoneDirectoryException.class, () -> loader.loadSnapshot(System.currentTimeMillis()));
    }

    @Test
    void cyclicMergeChainFailsSnapshotLoad() {
        insertNode(981, "host981:1981", "peer981:2981");
        insertNode(982, "host982:1982", "peer982:2982");
        insertUnit(981, 981);
        insertUnit(982, 982);
        insertMerge("merge-test-cycle-1", "2026-01-01 00:00:00", "981", 982, "991");
        insertMerge("merge-test-cycle-2", "2026-02-01 00:00:00", "982", 981, "992");

        assertThrows(ZoneDirectoryException.class, () -> loader.loadSnapshot(System.currentTimeMillis()));
    }
}
