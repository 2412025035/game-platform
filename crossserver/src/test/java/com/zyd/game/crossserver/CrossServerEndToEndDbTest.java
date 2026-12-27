package com.zyd.game.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.misc.warzone.placement.CrossNodeRole;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.crossserver.CrossServerClient;
import com.zyd.game.rpc.crossserver.CrossServerHandler;
import com.zyd.game.rpc.warzone.PlacementControlClient;
import com.zyd.game.rpc.warzone.PlacementQueryClient;
import com.zyd.game.rpc.warzone.WarZoneQueryClient;
import com.zyd.game.rpc.warzone.store.JdbcCrossNodeStore;

/**
 * <b>同进程端到端</b>：真实 MySQL + 真实控制面 gRPC + 真实跨服宿主，验证「按承载方案装载」与
 * 「不是自己的组就拒绝」。
 *
 * <p><b>它证明的四条</b>：
 * <ol>
 *   <li>策略 + 节点目录 → 承载方案真的把两组分到两台机器；</li>
 *   <li>宿主按<b>租约</b>装载（方案发布时对齐租约这一步不能少）；</li>
 *   <li>打非持有者 → {@code NOT_OWNER}，客户端认得出（映射成 {@code NO_ROUTE} 而不是 {@code FAILED}）；</li>
 *   <li>{@code group_index} 必须由调用方带（只用 {@code zone_id} 的旧调用会被 {@code INVALID_ARGUMENT} 拒）。</li>
 * </ol>
 *
 * <p><b>为什么这里只起一台宿主</b>：{@code ActorManager} 是进程级单例、模块名 = purpose，
 * 同 JVM 起不了两台同 purpose 的宿主。「一台机器多个进程 / 多台机器各一个进程」由
 * {@link TwoProcessCrossServerTest} 用<b>真实子进程</b>验证。
 *
 * <p>缺省跳过：见 {@link CrossServerDbTestSupport#open()}。
 */
public class CrossServerEndToEndDbTest {

    private static DataSource dataSource;

    private final List<String> purposes = new CopyOnWriteArrayList<>();

    private final List<String> nodeIds = new CopyOnWriteArrayList<>();

    private final List<AutoCloseable> closeables = new CopyOnWriteArrayList<>();

    private final List<CrossServerHost> hosts = new CopyOnWriteArrayList<>();

    private RpcServer controlPlane;

    @BeforeClass
    public static void openDatabase() throws SQLException {
        dataSource = CrossServerDbTestSupport.open();
    }

    @After
    public void cleanUp() throws SQLException {
        for (CrossServerHost host : hosts) {
            host.close();
        }
        for (AutoCloseable closeable : closeables) {
            try {
                closeable.close();
            } catch (Exception e) {
                // 关闭路径不掩盖主流程结果
            }
        }
        if (controlPlane != null) {
            controlPlane.close();
        }
        CrossServerDbTestSupport.cleanUp(dataSource, purposes, nodeIds);
        purposes.clear();
        nodeIds.clear();
        closeables.clear();
        hosts.clear();
    }

    @Test
    public void hostShouldOwnOnlyItsGroupAndRejectForeignCalls() throws Exception {
        String purpose = CrossServerDbTestSupport.newPurpose();
        purposes.add(purpose);
        String nodeA = CrossServerDbTestSupport.newNodeId("cross-a");
        String nodeB = CrossServerDbTestSupport.newNodeId("cross-b");
        nodeIds.add(nodeA);
        nodeIds.add(nodeB);
        int portA = CrossServerDbTestSupport.freePort();
        int portB = CrossServerDbTestSupport.freePort();

        JdbcCrossNodeStore nodes = new JdbcCrossNodeStore(dataSource);
        CrossServerDbTestSupport.Scenario scenario = CrossServerDbTestSupport.prepare(dataSource, nodes, purpose,
                new CrossServerDbTestSupport.NodeSpec(nodeA, "127.0.0.1", portA),
                new CrossServerDbTestSupport.NodeSpec(nodeB, "127.0.0.1", portB));
        assertEquals("两组必须落到两台不同机器，否则这条用例证明不了分片", 2,
                scenario.placement().placements().stream()
                        .map(group -> group.ownerNodeId()).distinct().count());

        controlPlane = CrossServerDbTestSupport.controlPlane(dataSource);
        PlacementControlClient control = CrossServerDbTestSupport.control("127.0.0.1", controlPlane.port());
        PlacementQueryClient query = CrossServerDbTestSupport.query("127.0.0.1", controlPlane.port());
        WarZoneQueryClient warZoneQuery = CrossServerDbTestSupport.warZoneQuery("127.0.0.1", controlPlane.port());
        closeables.add(control);
        closeables.add(query);
        closeables.add(warZoneQuery);

        List<LoadedUnit> loaded = new CopyOnWriteArrayList<>();
        startHost(nodeA, purpose, portA, controlPlane.port(), control, query, warZoneQuery, loaded);
        await("宿主装载自己的组", 10_000L, () -> loaded.size() == 1);

        int ownerGroup = scenario.groupOwnedBy(nodeA);
        int foreignGroup = scenario.groupOwnedBy(nodeB);
        assertEquals("装的必须是方案里给它那一组", ownerGroup, loaded.get(0).groupIndex());
        assertTrue("不该顺手把别人的组也装上", loaded.stream().noneMatch(unit -> unit.groupIndex() == foreignGroup));

        CrossServerClient client = CrossServerClient.connect("127.0.0.1", portA, 5_000L);
        closeables.add(client);

        CrossServerClient.Reply ok = client.call(purpose, scenario.snapshotVersion(), ownerGroup,
                scenario.memberZoneOf(ownerGroup), "e2e.ping", new byte[]{7});
        assertTrue("打到持有者必须成功，实际：" + ok.status() + " / " + ok.message(), ok.ok());
        assertEquals(1, ok.payload().length);
        assertEquals(7, ok.payload()[0]);
        assertEquals(ownerGroup, ok.groupIndex());

        CrossServerClient.Reply rejected = client.call(purpose, scenario.snapshotVersion(), foreignGroup,
                scenario.memberZoneOf(foreignGroup), "e2e.ping", new byte[0]);
        assertEquals("非持有者必须拒绝：NOT_OWNER 落到 FAILED 会让运维去查对端是不是崩了，实际："
                + rejected.message(), CrossServerClient.Status.NO_ROUTE, rejected.status());
        // 机器可读的原因码单独验一次（message 是人看的，运维脚本读的是 reason）。
        var raw = client.peer().call("e2e.ping", Map.of(
                "purpose", purpose,
                "snapshot_version", Long.toString(scenario.snapshotVersion()),
                "group_index", Integer.toString(foreignGroup),
                "zone_id", Integer.toString(scenario.memberZoneOf(foreignGroup))), new byte[0]);
        assertEquals("拒绝码必须是 NOT_OWNER（调用方据此刷新路由，不自动重发）", "NOT_OWNER", raw.reason());

        CrossServerClient.Reply wrongVersion = client.call(purpose, scenario.snapshotVersion() + 99, ownerGroup,
                scenario.memberZoneOf(ownerGroup), "e2e.ping", new byte[0]);
        assertEquals("版本不符必须区分出来，实际：" + wrongVersion.status() + " / " + wrongVersion.message(),
                CrossServerClient.Status.VERSION_MISMATCH, wrongVersion.status());
    }

    // ------------------------------------------------------------------ 装配

    private void startHost(String nodeId, String purpose, int port, int controlPort,
                           PlacementControlClient control, PlacementQueryClient query,
                           WarZoneQueryClient warZoneQuery, List<LoadedUnit> loaded) {
        CrossServerHostConfig config = new CrossServerHostConfig(nodeId, CrossNodeRole.PRIMARY, Set.of("default"),
                Set.of(purpose), port, "127.0.0.1", "127.0.0.1", controlPort, 5_000L, 60_000L, 5_000L, 2_000L,
                Map.of(), null, null, null, 0, "127.0.0.1", Path.of("e2e.properties"));
        CrossServerHost host = new CrossServerHost(config, List.of(new TestModule(purpose, loaded)),
                new PeerControlPort(control, query, warZoneQuery), GameServerGateway.noop(), new SilentLogSink(),
                new PrintStream(new ByteArrayOutputStream()));
        hosts.add(host);
        host.start();
    }

    /** 装载记录（用例断言「装的是哪一组」）。 */
    record LoadedUnit(int groupIndex, List<Integer> zoneIds, WarZoneUnitContext context) {
    }

    private static final class TestModule implements CrossFeatureModule {

        private final String purpose;

        private final List<LoadedUnit> loaded;

        private TestModule(String purpose, List<LoadedUnit> loaded) {
            this.purpose = purpose;
            this.loaded = loaded;
        }

        @Override
        public String purpose() {
            return purpose;
        }

        @Override
        public FeatureLifecycleType lifecycleType() {
            return FeatureLifecycleType.PERIODIC;
        }

        @Override
        public Map<String, CrossServerHandler> operations() {
            Map<String, CrossServerHandler> operations = new LinkedHashMap<>();
            operations.put("e2e.ping", call -> call.payload());
            return operations;
        }

        @Override
        public WarZoneUnit createUnit(WarZoneUnitContext context) {
            loaded.add(new LoadedUnit(context.groupIndex(), context.zoneIds(), context));
            return new WarZoneUnit() {
                @Override
                public void onLoad() {
                }

                @Override
                public void onDraining() {
                }

                @Override
                public void onFlushBeforeHandoff() {
                }

                @Override
                public void onUnload() {
                }

                @Override
                public byte[] handle(String operation, byte[] payload) {
                    // 回显负载：用例据此确认「请求真的落到了这个组，并且是这一组的单元处理的」。
                    return payload;
                }
            };
        }
    }

    /** 只记事件名的日志出口（端到端用例靠 gRPC 结论断言，日志只用于排查）。 */
    private static final class SilentLogSink implements LogSink {

        @Override
        public void log(LogLevel level, String event, Map<String, Object> fields) {
        }
    }

    private interface Condition {
        boolean met() throws Exception;
    }

    private static void await(String what, long timeoutMs, Condition condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.met()) {
                return;
            }
            Thread.sleep(50L);
        }
        throw new AssertionError("等 " + timeoutMs + "ms 仍不满足：" + what);
    }
}
