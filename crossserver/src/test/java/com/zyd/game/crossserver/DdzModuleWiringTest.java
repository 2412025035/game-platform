package com.zyd.game.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.Test;

import com.zyd.game.crossserver.match.DdzMatchModule;
import com.zyd.game.crossserver.match.DdzRoomModule;
import com.zyd.game.misc.match.MatchQueueStore;
import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.CrossNodeRole;
import com.zyd.game.misc.warzone.placement.LeaseGrant;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.rpc.crossserver.CrossServerHandler;
import com.zyd.game.rpc.match.MatchCalls;
import com.zyd.game.rpc.match.RoomCalls;

/**
 * A2 装配守卫：两个跨服玩法模块 purpose 分开、能经 {@code ServiceLoader} 发现、
 * 宿主能同时装载而不报 purpose 冲突。
 */
public class DdzModuleWiringTest {

    private static CrossServerHostConfig config(Set<String> purposes) {
        return new CrossServerHostConfig("cross-1", CrossNodeRole.PRIMARY, Set.of("default"), purposes, 0,
                "127.0.0.1", "127.0.0.1", 9527, 5_000L, 15_000L, 5_000L, 2_000L, Map.of(), null,
                new CrossServerHostConfig.MatchQueueRedis("127.0.0.1", 6379, 0), null, 0, "127.0.0.1",
                Path.of("wiring.properties"));
    }

    @Test
    public void matchAndRoomPurposesAreDistinct() {
        assertEquals("ddz-match", MatchCalls.PURPOSE);
        assertEquals("ddz-room", RoomCalls.PURPOSE);
        assertNotEquals(MatchCalls.PURPOSE, RoomCalls.PURPOSE);
        assertEquals("ddz-match", new DdzMatchModule((MatchQueueStore) null).purpose());
        assertEquals("ddz-room", new DdzRoomModule().purpose());
    }

    @Test
    public void productionServiceFileRegistersBothModules() throws Exception {
        // 生产 resources（target/classes）里必须有 ServiceLoader 注册文件，且同时列出两个模块。
        Path services = Path.of("target", "classes", "META-INF", "services",
                "com.zyd.game.crossserver.CrossFeatureModule");
        assertTrue("生产 services 文件不存在：" + services.toAbsolutePath(), Files.isRegularFile(services));
        String text = Files.readString(services, StandardCharsets.UTF_8);
        assertTrue(text.contains("com.zyd.game.crossserver.match.DdzMatchModule"));
        assertTrue(text.contains("com.zyd.game.crossserver.match.DdzRoomModule"));
    }

    @Test
    public void bootstrapFiltersDiscoveredModulesByConfiguredPurposes() {
        List<CrossFeatureModule> discovered = List.of(
                new DdzMatchModule((MatchQueueStore) null),
                new DdzRoomModule(),
                new OtherModule("activity_a"));
        List<CrossFeatureModule> both = CrossServerBootstrap.filterModules(
                config(Set.of("ddz-match", "ddz-room")), discovered);
        assertEquals(2, both.size());
        assertEquals(Set.of("ddz-match", "ddz-room"),
                Set.of(both.get(0).purpose(), both.get(1).purpose()));

        List<CrossFeatureModule> other = CrossServerBootstrap.filterModules(
                config(Set.of("activity_a")), discovered);
        assertEquals(List.of("activity_a"), other.stream().map(CrossFeatureModule::purpose).toList());
    }

    @Test
    public void hostAcceptsBothModulesWithoutPurposeConflict() {
        CrossServerHostConfig config = config(Set.of("ddz-match", "ddz-room"));
        CrossServerHost host = new CrossServerHost(config,
                List.of(new DdzMatchModule((MatchQueueStore) null), new DdzRoomModule()),
                new StubControl(), GameServerGateway.noop(), (level, event, fields) -> { },
                new PrintStream(new ByteArrayOutputStream()));
        // 构造期即校验 purpose 冲突与「配置的 purpose 必须有模块」；走到这里说明没有冲突。
        assertTrue(host.gameServers() != null);
    }

    /** 没配置的 purpose 模块：用来验证过滤只放行配置点名的模块。 */
    private static final class OtherModule implements CrossFeatureModule {

        private final String purpose;

        OtherModule(String purpose) {
            this.purpose = purpose;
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
            return Map.of();
        }

        @Override
        public WarZoneUnit createUnit(WarZoneUnitContext context) {
            throw new UnsupportedOperationException();
        }
    }

    /** 宿主构造期不碰控制面；只满足构造参数的最小替身。 */
    private static final class StubControl implements CrossShardCoordinator.ControlPort {

        @Override
        public CrossNodeInfo register(CrossNodeInfo self) {
            return self;
        }

        @Override
        public List<LeaseGrant> renew(String nodeId, long generation, List<ShardKey> shards, long nowMs) {
            return new ArrayList<>();
        }

        @Override
        public List<CrossShardCoordinator.ShardAssignment> assignmentsOf(String nodeId) {
            return new ArrayList<>();
        }

        @Override
        public Optional<Long> reportFlushed(ShardKey key, long ownerEpoch, String stateDigest) {
            return Optional.empty();
        }

        @Override
        public Optional<String> revertHandoff(ShardKey key, long ownerEpoch, String nodeId, String reason) {
            return Optional.empty();
        }
    }
}
