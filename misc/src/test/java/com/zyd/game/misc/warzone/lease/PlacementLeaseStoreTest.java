package com.zyd.game.misc.warzone.lease;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.zyd.game.jdbc.RowMapper;
import com.zyd.game.jdbc.SqlExecutor;
import com.zyd.game.jdbc.SqlTransactionRunner;

/**
 * {@link JdbcPlacementLeaseStore} 的确定性用例（M1 §6 + M2 终态路由快照）：
 * 条件更新（begin-drain / complete-handoff / rollback / force-handoff）、
 * {@code EPOCH_CONFLICT} / {@code STATE_CONFLICT} / {@code NOT_FOUND}、幂等 import-static、
 * 同事务写路由行、路由写失败整事务回滚、审计流水与文件 JSONL 转义。
 *
 * <p>用内存版 {@link SqlTransactionRunner} 模拟 {@code game_unit_lease} +
 * {@code control_plane_unit_route} + {@code nodeconfig} 与事务回滚语义，不依赖真实数据库。
 */
public class PlacementLeaseStoreTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static final UnitRouteSpec ROUTE = new UnitRouteSpec("r1", "b-shell-100", "1.2.0");

    private static final UnitRouteSpec ROUTE_OLD = new UnitRouteSpec("r0", "b-shell-0", "");

    private static final class Row {

        int unitId;

        int ownerNodeId;

        long ownerEpoch;

        String state;

        long leaseExpireAtMs;

        long updatedAtMs;

        Row(int unitId, int ownerNodeId, long ownerEpoch, String state) {
            this.unitId = unitId;
            this.ownerNodeId = ownerNodeId;
            this.ownerEpoch = ownerEpoch;
            this.state = state;
        }

        Row copy() {
            Row row = new Row(unitId, ownerNodeId, ownerEpoch, state);
            row.leaseExpireAtMs = leaseExpireAtMs;
            row.updatedAtMs = updatedAtMs;
            return row;
        }
    }

    private static final class RouteRow {

        int unitId;

        String releaseGroup;

        String peerHostPort;

        String minClientAsset;

        String minClientVersion;

        boolean held;

        long routeVersion;

        long ttlMs;

        long updatedAtMs;

        RouteRow(int unitId, String releaseGroup, String peerHostPort, String minClientAsset,
                 String minClientVersion, long routeVersion, long ttlMs, long updatedAtMs) {
            this.unitId = unitId;
            this.releaseGroup = releaseGroup;
            this.peerHostPort = peerHostPort;
            this.minClientAsset = minClientAsset;
            this.minClientVersion = minClientVersion;
            this.routeVersion = routeVersion;
            this.ttlMs = ttlMs;
            this.updatedAtMs = updatedAtMs;
        }

        RouteRow copy() {
            RouteRow row = new RouteRow(unitId, releaseGroup, peerHostPort, minClientAsset,
                    minClientVersion, routeVersion, ttlMs, updatedAtMs);
            row.held = held;
            return row;
        }
    }

    /** 内存版租约 + 路由表 + 事务回滚：按 SQL 常量识别各类更新。 */
    private static final class FakeLeaseSql implements SqlTransactionRunner {

        final Map<Integer, Row> rows = new LinkedHashMap<>();

        final Map<Integer, RouteRow> routes = new LinkedHashMap<>();

        final Map<Integer, String> nodePeers = new LinkedHashMap<>();

        @Override
        public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            assertTrue("只应执行 SELECT_ALL：" + sql, sql.equals(JdbcPlacementLeaseStore.SELECT_ALL));
            List<T> result = new ArrayList<>();
            for (Row row : rows.values()) {
                result.add(mapRow(mapper, row));
            }
            return result;
        }

        @Override
        public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... args) {
            assertTrue("只应执行 SELECT_ONE：" + sql, sql.equals(JdbcPlacementLeaseStore.SELECT_ONE));
            Row row = rows.get((Integer) args[0]);
            return row == null ? Optional.empty() : Optional.of(mapRow(mapper, row));
        }

        private static <T> T mapRow(RowMapper<T> mapper, Row row) {
            try {
                return mapper.map((ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                        new Class<?>[] {ResultSet.class}, (proxy, method, args) -> {
                            String name = method.getName();
                            if ((name.equals("getInt") || name.equals("getLong") || name.equals("getString"))
                                    && args != null && args.length == 1 && args[0] instanceof String) {
                                String column = (String) args[0];
                                Object value = switch (column) {
                                    case "ZoneUnitId" -> Integer.valueOf(row.unitId);
                                    case "OwnerNodeId" -> Integer.valueOf(row.ownerNodeId);
                                    case "OwnerEpoch" -> Long.valueOf(row.ownerEpoch);
                                    case "State" -> row.state;
                                    case "LeaseExpireAtMs" -> Long.valueOf(row.leaseExpireAtMs);
                                    case "UpdatedAtMs" -> Long.valueOf(row.updatedAtMs);
                                    default -> throw new IllegalStateException("测试 Fake 不认识列：" + column);
                                };
                                if (name.equals("getInt")) {
                                    return Integer.valueOf(((Number) value).intValue());
                                }
                                if (name.equals("getLong")) {
                                    return Long.valueOf(((Number) value).longValue());
                                }
                                return String.valueOf(value);
                            }
                            throw new UnsupportedOperationException("测试 Fake ResultSet 不支持：" + name);
                        }));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public OptionalLong queryLong(String sql, Object... args) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<String> queryString(String sql, Object... args) {
            assertTrue("只应执行 SELECT_NODE_PEER：" + sql,
                    sql.equals(JdbcPlacementLeaseStore.SELECT_NODE_PEER));
            return Optional.ofNullable(nodePeers.get((Integer) args[0]));
        }

        @Override
        public int update(String sql, Object... args) {
            if (sql.equals(JdbcPlacementLeaseStore.MARK_DRAINING)) {
                int unitId = (Integer) args[1];
                long expectedEpoch = (Long) args[2];
                Row row = rows.get(unitId);
                if (row == null || row.ownerEpoch != expectedEpoch || !row.state.equals("ACTIVE")) {
                    return 0;
                }
                row.state = "DRAINING";
                row.updatedAtMs = (Long) args[0];
                return 1;
            }
            if (sql.equals(JdbcPlacementLeaseStore.COMPLETE_HANDOFF)) {
                int target = (Integer) args[0];
                int unitId = (Integer) args[2];
                long expectedEpoch = (Long) args[3];
                Row row = rows.get(unitId);
                if (row == null || row.ownerEpoch != expectedEpoch || !row.state.equals("FLUSHED")) {
                    return 0;
                }
                row.ownerNodeId = target;
                row.ownerEpoch++;
                row.state = "ACTIVE";
                row.leaseExpireAtMs = 0;
                row.updatedAtMs = (Long) args[1];
                return 1;
            }
            if (sql.equals(JdbcPlacementLeaseStore.FORCE_HANDOFF)) {
                int target = (Integer) args[0];
                int unitId = (Integer) args[2];
                long expectedEpoch = (Long) args[3];
                Row row = rows.get(unitId);
                if (row == null || row.ownerEpoch != expectedEpoch) {
                    return 0;
                }
                row.ownerNodeId = target;
                row.ownerEpoch++;
                row.state = "ACTIVE";
                row.leaseExpireAtMs = 0;
                row.updatedAtMs = (Long) args[1];
                return 1;
            }
            if (sql.equals(JdbcPlacementLeaseStore.INSERT_STATIC)) {
                int unitId = (Integer) args[0];
                if (rows.containsKey(unitId)) {
                    return 0;
                }
                int owner = (Integer) args[1];
                Row row = new Row(unitId, owner, 1L, "ACTIVE");
                row.updatedAtMs = (Long) args[2];
                rows.put(unitId, row);
                return 1;
            }
            if (sql.equals(JdbcPlacementLeaseStore.BUMP_ROUTE_VERSION)) {
                RouteRow route = routes.get((Integer) args[1]);
                if (route == null) {
                    return 0;
                }
                route.routeVersion++;
                route.updatedAtMs = (Long) args[0];
                return 1;
            }
            if (sql.equals(JdbcPlacementLeaseStore.UPDATE_ROUTE)) {
                RouteRow route = routes.get((Integer) args[5]);
                if (route == null) {
                    return 0;
                }
                route.releaseGroup = (String) args[0];
                route.peerHostPort = (String) args[1];
                route.minClientAsset = (String) args[2];
                route.minClientVersion = (String) args[3];
                route.routeVersion++;
                route.updatedAtMs = (Long) args[4];
                return 1;
            }
            if (sql.equals(JdbcPlacementLeaseStore.INSERT_ROUTE)) {
                int unitId = (Integer) args[0];
                if (routes.containsKey(unitId)) {
                    return 0;
                }
                routes.put(unitId, new RouteRow(unitId, (String) args[1], (String) args[2],
                        (String) args[3], (String) args[4], 1L, (Long) args[5], (Long) args[6]));
                return 1;
            }
            throw new UnsupportedOperationException("测试 Fake 不认识 SQL：" + sql);
        }

        @Override
        public int[] batch(String sql, List<Object[]> batchArgs) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T inTransaction(Function<SqlExecutor, T> work) {
            Map<Integer, Row> rowsBackup = new LinkedHashMap<>();
            for (Map.Entry<Integer, Row> entry : rows.entrySet()) {
                rowsBackup.put(entry.getKey(), entry.getValue().copy());
            }
            Map<Integer, RouteRow> routesBackup = new LinkedHashMap<>();
            for (Map.Entry<Integer, RouteRow> entry : routes.entrySet()) {
                routesBackup.put(entry.getKey(), entry.getValue().copy());
            }
            try {
                return work.apply(this);
            } catch (RuntimeException e) {
                rows.clear();
                rows.putAll(rowsBackup);
                routes.clear();
                routes.putAll(routesBackup);
                throw e;
            }
        }

        void markFlushed(int unitId) {
            Row row = rows.get(unitId);
            row.state = "FLUSHED";
        }
    }

    private final FakeLeaseSql sql = new FakeLeaseSql();

    private final List<PlacementAuditEntry> audits = new ArrayList<>();

    {
        sql.nodePeers.put(1, "peer1:1001");
        sql.nodePeers.put(2, "peer2:1002");
        sql.nodePeers.put(3, "peer3:1003");
        sql.nodePeers.put(9, "peer9:1009");
    }

    private final JdbcPlacementLeaseStore store = new JdbcPlacementLeaseStore(sql,
            () -> 1_700_000_000_000L, audits::add, "test", 180_000L);

    private static void assertCode(PlacementLeaseException.Code expected, Runnable action) {
        PlacementLeaseException error = assertThrows(PlacementLeaseException.class, action::run);
        assertEquals(expected, error.code());
    }

    @Test
    public void beginDrainAndCompleteHandoffUpdateConditionallyAndAudit() {
        assertEquals(1, store.importStatic(Map.of(70, 1), ROUTE_OLD, "alice", "导入静态归属"));
        assertEquals(UnitLeaseState.ACTIVE, store.find(70).orElseThrow().state());
        assertEquals(1L, store.find(70).orElseThrow().ownerEpoch());
        assertEquals("IMPORT_STATIC", audits.get(0).action());
        assertEquals(1, audits.get(0).toOwnerNodeId());
        RouteRow imported = sql.routes.get(70);
        assertEquals("r0", imported.releaseGroup);
        assertEquals("peer1:1001", imported.peerHostPort);
        assertEquals("b-shell-0", imported.minClientAsset);
        assertEquals(1L, imported.routeVersion);

        UnitLease draining = store.beginDrain(70, 1L, "alice", "例行迁服");
        assertEquals(UnitLeaseState.DRAINING, draining.state());
        assertEquals("begin-drain 同事务推进路由版本", 2L, sql.routes.get(70).routeVersion);
        PlacementAuditEntry drainAudit = audits.get(audits.size() - 1);
        assertEquals("BEGIN_DRAIN", drainAudit.action());
        assertEquals("ACTIVE", drainAudit.fromState());
        assertEquals("DRAINING", drainAudit.toState());

        // 还没刷完就 complete-handoff：状态冲突（不是 FLUSHED）
        assertCode(PlacementLeaseException.Code.STATE_CONFLICT,
                () -> store.completeHandoff(70, 2, 1L, ROUTE, "bob", "提前切主"));
        assertCode(PlacementLeaseException.Code.STATE_CONFLICT,
                () -> store.beginDrain(70, 1L, "bob", "重复排空"));

        sql.markFlushed(70);
        UnitLease completed = store.completeHandoff(70, 2, 1L, ROUTE, "bob", "切到 2 号");
        assertEquals(2, completed.ownerNodeId());
        assertEquals(2L, completed.ownerEpoch());
        assertEquals(UnitLeaseState.ACTIVE, completed.state());
        RouteRow switched = sql.routes.get(70);
        assertEquals("r1", switched.releaseGroup);
        assertEquals("路由同事务指向新 owner 的 PeerHostPort", "peer2:1002", switched.peerHostPort);
        assertEquals("b-shell-100", switched.minClientAsset);
        assertEquals("1.2.0", switched.minClientVersion);
        assertEquals(3L, switched.routeVersion);
        PlacementAuditEntry completeAudit = audits.get(audits.size() - 1);
        assertEquals("COMPLETE_HANDOFF", completeAudit.action());
        assertEquals("FLUSHED", completeAudit.fromState());
        assertEquals(1, completeAudit.fromOwnerNodeId());
        assertEquals(2, completeAudit.toOwnerNodeId());
        assertEquals(1L, completeAudit.fromOwnerEpoch());
        assertEquals(2L, completeAudit.toOwnerEpoch());

        // 过期 expectedEpoch：明确 EPOCH_CONFLICT
        assertCode(PlacementLeaseException.Code.EPOCH_CONFLICT,
                () -> store.beginDrain(70, 1L, "carol", "用旧 epoch 再切"));
        // 不存在的单元
        assertCode(PlacementLeaseException.Code.NOT_FOUND,
                () -> store.beginDrain(999, 1L, "carol", "不存在的单元"));
        assertTrue(store.find(999).isEmpty());
    }

    @Test
    public void routeWriteFailureRollsBackLeaseTransaction() {
        store.importStatic(Map.of(70, 1), ROUTE_OLD, "alice", "导入");
        store.beginDrain(70, 1L, "alice", "切主");
        sql.markFlushed(70);
        // 注入路由行缺失：complete-handoff 的租约更新与路由更新必须整事务回滚
        sql.routes.remove(70);

        assertCode(PlacementLeaseException.Code.NOT_FOUND,
                () -> store.completeHandoff(70, 2, 1L, ROUTE, "bob", "路由行缺失"));

        UnitLease after = store.find(70).orElseThrow();
        assertEquals("路由写失败不得留下已切换的租约状态", UnitLeaseState.FLUSHED, after.state());
        assertEquals(1, after.ownerNodeId());
        assertEquals(1L, after.ownerEpoch());
        assertTrue(sql.routes.isEmpty());
    }

    @Test
    public void missingNodePeerRollsBackLeaseTransaction() {
        store.importStatic(Map.of(70, 1), ROUTE_OLD, "alice", "导入");
        store.beginDrain(70, 1L, "alice", "切主");
        sql.markFlushed(70);
        long routeVersionBefore = sql.routes.get(70).routeVersion;

        assertCode(PlacementLeaseException.Code.BAD_INPUT,
                () -> store.completeHandoff(70, 404, 1L, ROUTE, "bob", "目标节点无 peer"));

        UnitLease after = store.find(70).orElseThrow();
        assertEquals(UnitLeaseState.FLUSHED, after.state());
        assertEquals(1, after.ownerNodeId());
        assertEquals(routeVersionBefore, sql.routes.get(70).routeVersion);
    }

    @Test
    public void concurrentStyleConflictIsDeterministic() {
        store.importStatic(Map.of(70, 1), ROUTE_OLD, "alice", "导入");
        store.beginDrain(70, 1L, "alice", "第一个操作者");

        // 第二个操作者用同样的 expectedEpoch：条件更新 0 行 → 状态冲突，不会覆盖前一个结果
        assertCode(PlacementLeaseException.Code.STATE_CONFLICT,
                () -> store.beginDrain(70, 1L, "bob", "第二个操作者"));
        assertEquals(UnitLeaseState.DRAINING, store.find(70).orElseThrow().state());
        assertEquals(1L, store.find(70).orElseThrow().ownerEpoch());
        assertEquals("alice", audits.get(audits.size() - 1).operator());
    }

    @Test
    public void rollbackAndForceHandoffAdvanceEpochAndRoute() {
        store.importStatic(Map.of(70, 1), ROUTE_OLD, "alice", "导入");
        store.beginDrain(70, 1L, "alice", "切主");
        sql.markFlushed(70);
        store.completeHandoff(70, 2, 1L, ROUTE, "alice", "切到 2 号");

        // 回滚：等价 complete-handoff 指回旧主（1），epoch+1，路由指回旧组
        store.beginDrain(70, 2L, "bob", "准备回滚");
        sql.markFlushed(70);
        UnitLease rolledBack = store.rollback(70, 1, 2L, ROUTE_OLD, "bob", "回滚旧主");
        assertEquals(1, rolledBack.ownerNodeId());
        assertEquals(3L, rolledBack.ownerEpoch());
        assertEquals("r0", sql.routes.get(70).releaseGroup);
        assertEquals("peer1:1001", sql.routes.get(70).peerHostPort);
        assertEquals("ROLLBACK", audits.get(audits.size() - 1).action());

        // 紧急强切：跳过 FLUSHED，但必须 expectedEpoch 匹配
        assertCode(PlacementLeaseException.Code.EPOCH_CONFLICT,
                () -> store.forceHandoff(70, 9, 2L, ROUTE, "carol", "过期强切"));
        UnitLease forced = store.forceHandoff(70, 9, 3L, ROUTE, "carol", "紧急强切");
        assertEquals(9, forced.ownerNodeId());
        assertEquals(4L, forced.ownerEpoch());
        assertEquals(UnitLeaseState.ACTIVE, forced.state());
        assertEquals("peer9:1009", sql.routes.get(70).peerHostPort);
        assertEquals("FORCE_HANDOFF", audits.get(audits.size() - 1).action());

        // 服务层校验：强切必须二次确认 + 必填原因
        PlacementControlService service = new PlacementControlService(store);
        assertCode(PlacementLeaseException.Code.CONFIRM_REQUIRED,
                () -> service.forceHandoff(70, 1, 4L, ROUTE, "强切", "dave", false));
        assertCode(PlacementLeaseException.Code.BAD_INPUT,
                () -> service.forceHandoff(70, 1, 4L, ROUTE, " ", "dave", true));
        assertCode(PlacementLeaseException.Code.BAD_INPUT,
                () -> service.beginDrain(70, 4L, "", "dave"));
        assertCode(PlacementLeaseException.Code.BAD_INPUT,
                () -> service.beginDrain(70, 4L, "原因", " "));
    }

    @Test
    public void importStaticIsIdempotentAndRejectsZeroOwner() {
        assertEquals(1, store.importStatic(Map.of(70, 1), ROUTE_OLD, "alice", "导入"));
        // 已存在的行不覆盖，也不重复写审计或路由
        assertEquals(1, store.importStatic(Map.of(70, 2, 71, 3), ROUTE_OLD, "alice", "补导入"));
        assertEquals(1, store.find(70).orElseThrow().ownerNodeId());
        assertEquals(3, store.find(71).orElseThrow().ownerNodeId());
        assertEquals(71, store.find(71).orElseThrow().unitId());
        assertEquals(2, audits.size());
        assertEquals("IMPORT_STATIC", audits.get(0).action());
        assertEquals(71, audits.get(1).unitId());
        assertEquals(2, sql.routes.size());

        assertCode(PlacementLeaseException.Code.BAD_INPUT,
                () -> store.importStatic(Map.of(72, 0), ROUTE_OLD, "alice", "非法 owner"));
        assertCode(PlacementLeaseException.Code.BAD_INPUT,
                () -> store.importStatic(Map.of(), ROUTE_OLD, "alice", "空导入"));
        assertCode(PlacementLeaseException.Code.BAD_INPUT,
                () -> store.importStatic(Map.of(72, 1), ROUTE_OLD, "alice", " "));
    }

    @Test
    public void fileAuditLogWritesEscapedJsonLines() throws Exception {
        Path file = temp.getRoot().toPath().resolve("audit/placement-audit.jsonl");
        FilePlacementAuditLog log = new FilePlacementAuditLog(file);
        log.append(new PlacementAuditEntry(1_700_000_000_000L, 70, "FORCE_HANDOFF", "DRAINING", "ACTIVE",
                1, 2, 3L, 4L, "alice", "原因带\"引号\"与\n换行", "cli"));
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        assertEquals(1, lines.size());
        assertTrue(lines.get(0).contains("\"action\":\"FORCE_HANDOFF\""));
        assertTrue(lines.get(0).contains("\"unitId\":70"));
        assertTrue(lines.get(0).contains("原因带\\\"引号\\\"与\\n换行"));
        assertTrue(lines.get(0).contains("\"source\":\"cli\""));
    }
}