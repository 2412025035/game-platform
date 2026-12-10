package com.zyd.game.gameserver.warzone;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZoneNotPublishedException;
import com.zyd.game.misc.warzone.WarZonePartitionCalculator;
import com.zyd.game.misc.warzone.WarZoneQuery;
import com.zyd.game.misc.warzone.WarZoneRef;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.zone.ZoneDefinition;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.misc.zone.ZoneResourceDefinition;
import com.zyd.game.misc.zone.ZoneStatus;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.warzone.WarZoneQueryService;
import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.Assert.*;

/**
 * <b>游戏服战区模块的端到端</b>：真 gRPC loopback（端口 {@code 0} 由系统分配）+ 真刷新线程。
 *
 * <p><b>为什么用真 loopback 而不是替身客户端</b>：这一层的价值就是「把远端快照拉进本地缓存」，
 * 中间隔着 gRPC 的帧、marshaller、状态码映射与 deadline。替身客户端只能证明「调用形状对」，
 * 证明不了「拉回来的快照能用」。消费者角色本身的语义在 {@code server-rpc} 的
 * {@code WarZoneConsumerRolesTest}（11 条）里已经钉过，这里只钉<b>装配</b>。
 *
 * <p><b>四条断言对应四个会被踩到的边界</b>：
 * <ul>
 *   <li>启动首轮就绪 + 能按 zoneId 查到战区（正常路径）；</li>
 *   <li>{@code close()} 之后不再有刷新（否则关服时还在发 RPC，把正常关服写成故障）；</li>
 *   <li>发布服务不可达时<b>模块仍然起来</b>（拉不到只记失败，不阻塞游戏服启动）；</li>
 *   <li>未配置时什么都不起（默认关闭）。</li>
 * </ul>
 */
public class WarZoneGameModuleTest {

    private static final long DAY = 86_400_000L;

    private static final long T0 = 1_000L * DAY;

    private static final long BASIS = T0 + 10 * DAY;

    private static final String PURPOSE = "ranking";

    private static final String PERIOD = "2026-11-05";

    private final RecordingSink logs = new RecordingSink();

    private final String previousProperty = System.getProperty(WarZoneGameConfig.CONFIG_PATH_PROPERTY);

    private RpcServer server;

    @After
    public void tearDown() throws Exception {
        if (server != null) {
            server.close();
            server = null;
        }
        if (previousProperty == null) {
            System.clearProperty(WarZoneGameConfig.CONFIG_PATH_PROPERTY);
        } else {
            System.setProperty(WarZoneGameConfig.CONFIG_PATH_PROPERTY, previousProperty);
        }
    }

    @Test
    public void shouldLoadSnapshotAndAnswerQueries() throws Exception {
        long now = System.currentTimeMillis();
        startServer(snapshot(now));
        WarZoneGameModule module = WarZoneGameModule.start(
                new WarZoneGameConfig(PURPOSE, "127.0.0.1", server.port(), 10_000L, 3_000L), logs);
        try {
            assertTrue("启动首轮必须就绪，实际：" + module.readiness(now), module.readiness(now).ready());
            assertEquals("首轮必须拉到 v1", 1L, module.loadedVersion());

            WarZoneRef ref = module.warZoneOf(now, 1);
            assertNotNull("1 号服在名单里，必须能查到战区", ref);
            assertEquals(PURPOSE, ref.purpose());
            assertEquals(0, ref.groupIndex());
            assertNull("9 号服不在名单里 → 被排除（合法结果，不是异常）", module.warZoneOf(now, 9));

            // 管理命令（warzone_status）用的读面：远端三项 + 本地三项。
            assertEquals("远端修订号要能读到（乐观锁令牌）", 1L, module.revision());
            assertTrue("远端最新版本要能读到", module.latest().isPresent());
            assertTrue("远端此刻生效的版本要能读到", module.effectiveAt(now).isPresent());
            assertTrue("本地刷新计数要能读到", module.refreshCount() >= 1);
            assertEquals("不该有失败的刷新", 0L, module.failedRefreshCount());

            assertTrue("启动日志要带就绪结论", logs.events().contains(WarZoneGameModule.EVENT_STARTED));
        } finally {
            module.close();
        }
    }

    @Test
    public void closeShouldStopRefreshing() throws Exception {
        long now = System.currentTimeMillis();
        startServer(snapshot(now));
        WarZoneGameModule module = WarZoneGameModule.start(
                new WarZoneGameConfig(PURPOSE, "127.0.0.1", server.port(), 50L, 3_000L), logs);
        Thread.sleep(250L);
        assertTrue("关闭前应当已经刷过几轮，实际：" + module.role().refreshCount(),
                module.role().refreshCount() >= 1);

        // 计数在 close() 返回之后才读：close 会等「正在跑的那一轮」自然结束（这是角色的有意语义，
        // 中断它可能让一次发布写入回滚到一半），所以关闭瞬间计数还可能 +1。
        // 真正要钉的不变量是「close 返回之后不再有新的刷新」。
        // 注意必须把失败轮次也算进来：只关客户端不关角色时，后续刷新会全部失败，
        // 而 refreshCount 只统计成功轮次 —— 只看它会给出「关得很干净」的假象。
        module.close();
        long afterClose = module.role().refreshCount() + module.role().failedRefreshCount();
        Thread.sleep(300L);

        assertEquals("close 返回之后不能再有新的刷新（否则关服时还在发 RPC）", afterClose,
                module.role().refreshCount() + module.role().failedRefreshCount());
        assertTrue("关闭要有模块级日志", logs.events().contains(WarZoneGameModule.EVENT_STOPPED));
    }

    @Test
    public void startShouldNotFailWhenThePublishServiceIsDown() throws Exception {
        int deadPort = unusedPort();
        WarZoneGameModule module = WarZoneGameModule.start(
                new WarZoneGameConfig(PURPOSE, "127.0.0.1", deadPort, 200L, 1_000L), logs);
        try {
            assertFalse("拉不到不能算就绪", module.readiness(System.currentTimeMillis()).ready());
            assertTrue("必须记失败计数（角色会继续重试），实际：" + module.role().failedRefreshCount(),
                    module.role().failedRefreshCount() >= 1);
            assertTrue("启动日志仍要打出来（带 ready=false）", logs.events().contains(WarZoneGameModule.EVENT_STARTED));
        } finally {
            module.close();
        }
    }

    @Test
    public void shouldStartFromTheConfiguredFile() throws Exception {
        long now = System.currentTimeMillis();
        startServer(snapshot(now));
        Path config = Files.createTempFile("warzone-game-", ".properties");
        try {
            Files.writeString(config, "# 游戏服战区配置（用例生成）\n"
                    + "purpose=" + PURPOSE + "\n"
                    + "host=127.0.0.1\n"
                    + "port=" + server.port() + "\n"
                    + "refreshIntervalMs=5000\n"
                    + "deadlineMs=3000\n", StandardCharsets.UTF_8);
            System.setProperty(WarZoneGameConfig.CONFIG_PATH_PROPERTY, config.toString());

            Optional<WarZoneGameModule> module = WarZoneGameModule.startIfConfigured(logs);
            assertTrue("配了文件就必须起模块", module.isPresent());
            try {
                assertTrue("按文件启动后必须就绪", module.get().readiness(now).ready());
            } finally {
                module.get().close();
            }
        } finally {
            Files.deleteIfExists(config);
        }
    }

    @Test
    public void shouldBeDisabledWhenNotConfigured() {
        System.clearProperty(WarZoneGameConfig.CONFIG_PATH_PROPERTY);

        assertFalse("默认关闭", WarZoneGameModule.startIfConfigured(logs).isPresent());
        assertTrue("要留一行说明（否则「为什么没有战区」在日志里查不到）",
                logs.events().contains(WarZoneGameModule.EVENT_DISABLED));
    }

    // ------------------------------------------------------------------ 测试样例

    private void startServer(WarZoneSnapshot snapshot) {
        server = RpcServer.start(0, new WarZoneQueryService(new FakeQuery(snapshot)).bind());
    }

    /** 目录/规则/预览：两个服同一组，快照的生效区间覆盖「现在」。 */
    private static WarZoneSnapshot snapshot(long now) {
        List<ZoneDefinition> zones = new ArrayList<>();
        List<ZoneResourceDefinition> resources = new ArrayList<>();
        for (int zoneId = 1; zoneId <= 2; zoneId++) {
            zones.add(new ZoneDefinition(zoneId, "zone-" + zoneId, T0, ZoneStatus.OPEN, zoneId, null));
            resources.add(new ZoneResourceDefinition(zoneId, List.of(zoneId)));
        }
        ZoneDirectorySnapshot directory = new ZoneDirectorySnapshot(1L, 0L, zones, resources);
        PartitionPlan plan = WarZonePartitionCalculator.plan(
                new WarZoneRule.ExplicitList(PURPOSE, PERIOD, 1L, List.of(List.of(1, 2))), directory, BASIS);
        return WarZoneSnapshot.of(plan, 1L, now - DAY, -1L);
    }

    private static int unusedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** 只实现被测路径用得到的查询：{@code latest} 与按时刻查。 */
    private static final class FakeQuery implements WarZoneQuery {

        private final WarZoneSnapshot snapshot;

        private FakeQuery(WarZoneSnapshot snapshot) {
            this.snapshot = snapshot;
        }

        @Override
        public WarZoneSnapshot snapshotFor(String purpose, long atMs) {
            if (!snapshot.purpose().equals(purpose) || !snapshot.effectiveAt(atMs)) {
                throw new WarZoneNotPublishedException(purpose, atMs);
            }
            return snapshot;
        }

        @Override
        public Optional<WarZoneSnapshot> latestFor(String purpose) {
            return snapshot.purpose().equals(purpose) ? Optional.of(snapshot) : Optional.empty();
        }

        @Override
        public Optional<WarZoneSnapshot> versionFor(String purpose, long snapshotVersion) {
            return snapshot.purpose().equals(purpose) && snapshot.snapshotVersion() == snapshotVersion
                    ? Optional.of(snapshot) : Optional.empty();
        }

        @Override
        public List<WarZoneSnapshot> history(String purpose, long fromMs, long toMs) {
            return snapshot.purpose().equals(purpose) ? List.of(snapshot) : List.of();
        }

        @Override
        public long currentRevision(String purpose) {
            return snapshot.purpose().equals(purpose) ? 1L : 0L;
        }

        @Override
        public WarZoneRef warZoneOf(String purpose, long atMs, int zoneId) {
            return snapshotFor(purpose, atMs).warZoneOf(zoneId);
        }
    }

    /** 只记事件名（形状由 {@code Logs} 与发布侧的用例钉住）。 */
    private static final class RecordingSink implements LogSink {

        private final List<String> events = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void log(LogLevel level, String event, Map<String, Object> fields) {
            events.add(event);
        }

        private List<String> events() {
            return List.copyOf(events);
        }
    }
}
