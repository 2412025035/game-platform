package com.zyd.game.rpc.warzone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.misc.warzone.publish.PublishResult;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.warzone.consumer.WarZoneCrossServerModule;
import com.zyd.game.rpc.warzone.consumer.WarZoneCrossServerRole;

/**
 * {@link WarZoneCrossServerModule} 的装配与生命周期：<b>钉版本、关通道、两种失败不混淆</b>。
 *
 * <p><b>为什么不重复测「钉版本」本身</b>：那三条语义（固定、拒绝缺失版本、版本不符拒绝跟随）在
 * {@link WarZoneConsumerRolesTest} 里已经用真实 loopback 钉过了。这里只测模块补上的那一半 ——
 * 客户端归谁、失败时关不关、关掉之后数据还能不能用。这三件事错了都不会报错，只会在运行期慢慢漏
 * （通道挂着没人回收 / 关服时正在结算的消息找不到战区）。
 */
public class WarZoneCrossServerModuleTest {

    private static final long DEADLINE_MS = 5_000L;

    private static final String PURPOSE = WarZoneFixtures.PURPOSE;

    private TestWarZoneStore store;

    private RpcServer server;

    private RecordingSink sink;

    @Before
    public void startServer() {
        store = new TestWarZoneStore();
        sink = new RecordingSink();
        server = RpcServer.start(0, new WarZoneQueryService(store).bind());
    }

    @After
    public void stopServer() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    public void shouldPinVersionAndOwnTheClient() {
        publishV1();

        WarZoneCrossServerModule module = WarZoneCrossServerModule.pin(
                new WarZoneCrossServerModule.Config(PURPOSE, "127.0.0.1", server.port(), 1L, DEADLINE_MS), sink);
        try {
            assertEquals(1L, module.pinnedVersion());
            assertEquals("摘要必须与权威一致（跨进程比对就靠它）", digestOfV1(), module.digest());
            assertEquals(List.of(1, 2, 3, 4), module.members());
            assertEquals("路由必须带上所用版本", 1L, module.route(3).snapshotVersion());
            assertEquals(1, module.route(3).ref().groupIndex());

            module.verifyVersion(1L);
            try {
                module.verifyVersion(2L);
                fail("跨服不能自动跟随新版本：同一活动会跨版本，且两边都不报错");
            } catch (IllegalStateException expected) {
                assertTrue(expected.getMessage().contains("消息带 2"));
            }

            assertTrue("钉版本要留痕", sink.hasEvent(WarZoneCrossServerRole.EVENT_PINNED));
            assertTrue("装配完成要有模块级日志（含 memberCount）", sink.hasEvent(WarZoneCrossServerModule.EVENT_STARTED));
        } finally {
            module.close();
        }
    }

    @Test
    public void shouldRefuseToPinAMissingVersion() {
        publishV1();

        try {
            WarZoneCrossServerModule.pin(
                    new WarZoneCrossServerModule.Config(PURPOSE, "127.0.0.1", server.port(), 99L, DEADLINE_MS),
                    sink);
            fail("版本不存在时必须拒绝装配，不能退化成「用最新版本」");
        } catch (IllegalStateException expected) {
            assertTrue("要说明为什么不能退化，实际：" + expected.getMessage(),
                    expected.getMessage().contains("按版本启动会变成按当前启动"));
        }
    }

    /**
     * <b>「版本不存在」与「连不上」必须是两种异常</b>。
     *
     * <p>前者是配置错（改版本号），后者是链路问题（查网络）。把它们折成同一种，
     * 运维会去改一个本来正确的版本号 —— 而真正要修的是网络。
     */
    @Test
    public void shouldNotConflateTransportFailureWithMissingVersion() throws IOException {
        int deadPort = unusedPort();

        try {
            WarZoneCrossServerModule.pin(
                    new WarZoneCrossServerModule.Config(PURPOSE, "127.0.0.1", deadPort, 1L, 1_000L), sink);
            fail("连不上发布服务时必须抛（不能假装钉上了）");
        } catch (IllegalStateException e) {
            fail("连不上不能报成「版本不存在」（那会让运维去改版本号），实际：" + e.getMessage());
        } catch (RuntimeException expected) {
            // 传输异常原样抛出（gRPC 的 StatusRuntimeException）。
            assertFalse("传输失败不该被折成 IllegalStateException", expected instanceof IllegalStateException);
        }
    }

    /**
     * <b>关掉通道之后，固定的快照仍然可用</b>。
     *
     * <p>跨服关服时可能还有在途消息要路由；把「连接」与「数据」分开之后，关服不会让正在结算的那批消息
     * 突然找不到战区。这条语义如果被改成「close 清空快照」，现象是关服瞬间大量
     * 「该服不属于任何战区」——而日志里只会看到 close。
     */
    @Test
    public void closeShouldReleaseTheChannelButKeepThePinnedSnapshot() {
        publishV1();
        WarZoneCrossServerModule module = WarZoneCrossServerModule.pin(
                new WarZoneCrossServerModule.Config(PURPOSE, "127.0.0.1", server.port(), 1L, DEADLINE_MS), sink);

        module.close();
        module.close();

        assertEquals("关通道之后仍然能路由（在途工作还要用）", 1, module.route(3).ref().groupIndex());
        module.verifyVersion(1L);
        assertTrue("关闭要有模块级日志", sink.hasEvent(WarZoneCrossServerModule.EVENT_STOPPED));
    }

    @Test
    public void shouldRejectInvalidConfig() {
        expectIllegalArgument(() -> new WarZoneCrossServerModule.Config("", "h", 1, 1L, 1L));
        expectIllegalArgument(() -> new WarZoneCrossServerModule.Config(PURPOSE, "h", 0, 1L, 1L));
        expectIllegalArgument(() -> new WarZoneCrossServerModule.Config(PURPOSE, "h", 1, 0L, 1L));
        expectIllegalArgument(() -> new WarZoneCrossServerModule.Config(PURPOSE, "h", 1, 1L, 0L));
    }

    // ------------------------------------------------------------------ 测试样例

    private void publishV1() {
        PublishResult result = store.append(PURPOSE, WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4))),
                WarZoneFixtures.BASIS, -1L, 0L);
        assertTrue("用例前置：v1 必须发布成功，实际：" + result.reason(), result.published());
    }

    private String digestOfV1() {
        return store.latest(PURPOSE).orElseThrow().digest();
    }

    private static int unusedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** JUnit 4.12 没有 {@code assertThrows}（父 pom 钉的是 4.12）。 */
    private static void expectIllegalArgument(Runnable action) {
        try {
            action.run();
            fail("非法配置必须抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }

    private static final class RecordingSink implements LogSink {

        private final List<String> events = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void log(LogLevel level, String event, Map<String, Object> fields) {
            events.add(event);
        }

        private boolean hasEvent(String event) {
            return events.contains(event);
        }
    }
}
