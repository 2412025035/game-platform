package com.zyd.game.engine.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.message.cmd.CmdWireFixture;
import com.zyd.game.engine.transport.TransportManager;

import io.netty.channel.epoll.Epoll;

/**
 * <b>端到端（仅 Linux/epoll）：开了 {@code udp.gro} 之后，N 个数据报仍然是 N 条 —— 不丢、不合并。</b>
 * <p>
 * 这是 {@code udp.gro} 唯一能证伪的东西。它的风险不是"选项不生效"（那由
 * {@code DatagramSocketOptionTest} 在配置层挡住），而是<b>生效之后读出来的形状变了</b>：
 * 内核把同一批到达的数据报聚合起来，Netty 再拆开 —— 若某处拆错了，表现就是
 * "客户端发了 5 条，服务端只处理了 1 条"，而<b>没有任何报错</b>。
 *
 * <h2>判据为什么用 {@code droppedUnclaimedDatagrams()}</h2>
 * 那个计数器在 {@code UdpInboundHandler} 里<b>每个数据报 +1</b>（在分帧之前、认领检查处），
 * 所以它精确回答"引擎这一侧到底收到了几个<b>数据报</b>"：
 * <ul>
 *   <li>Netty 把 GRO 聚合结果拆成多个 {@code DatagramPacket} → 计数器 = N（正确）；</li>
 *   <li>聚合结果被当成<b>一个</b>数据报交上来 → 计数器 = 1（错误，且能一眼看出来）。</li>
 * </ul>
 * 用未认领会话来计数是<b>刻意的</b>：不需要走"登录拿票 → 发认领帧"那套（那会引入
 * 可靠通道与凭证过期等一堆无关变量），而"未认领 → 整包丢弃 + 计数"这条路径本身就稳定。
 *
 * <h2>它不能证明什么（写清楚，别误读）</h2>
 * <b>不能</b>证明"内核真的发生了聚合" —— 聚合只在同一批到达时触发，回环上还未必走 NAPI/GRO。
 * 用例能稳定证明的是<b>安全的那一半</b>：开了之后不丢、不合并。
 * 想验聚合本身要在真网卡上抓包/看 {@code /proc/net/snmp} 的 UDPInDatagrams 与
 * {@code udp_gro} 统计，那属于压测环境的事。
 */
public class UdpGroDatagramCountTest {

    /** 一次发多少个数据报。取 20：足够大到"合并了会立刻看出来"，又小到不会撑爆回环缓冲。 */
    private static final int DATAGRAMS = 20;

    /** 心跳的消息类型（协议里的 1 字节类型字段）；未认领会话会被整包丢弃并计数。 */
    private static final byte[] HEARTBEAT = new byte[] {0, 0, 0, 1, 1};

    private String originalConfigPath;
    private String originalWorkspacePath;
    private String originalProtoDescPath;
    private String originalProtoMappingPath;

    private GameServerEngine engine;
    private TransportManager transportManager;
    private UdpSessionManager udpSessionManager;
    private int udpPort;

    @Before
    public void startUdpEngineWithGro() throws Throwable {
        Assume.assumeTrue("只在 Linux/epoll 上可验：没有 epoll 时 udp.gro 本来就该启动失败"
                + "（那一半由 DatagramSocketOptionTest 守）", Epoll.isAvailable());

        originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
        originalWorkspacePath = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
        originalProtoDescPath = System.getProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
        originalProtoMappingPath = System.getProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);

        Path baseDir = Files.createTempDirectory("engine-gro-base");
        Path workspaceDir = Files.createTempDirectory("engine-gro-workspace");
        Path protoDir = Files.createTempDirectory("engine-gro-proto");
        CmdWireFixture.write(protoDir);
        Files.writeString(baseDir.resolve("engine.yaml"), String.join("\n",
                "host: \"127.0.0.1\"",
                "tcpServerPort: 0",
                "tcpInByteNumLimit: 4096",
                ""), StandardCharsets.UTF_8);
        Files.writeString(baseDir.resolve("transport.yaml"), String.join("\n",
                "transportEngines:",
                "  - className: \"" + UdpNettyEngine.class.getName() + "\"",
                "    port: 0",
                "    udp:",
                "      maxDatagramBytes: 8192",
                "      gro: true",
                ""), StandardCharsets.UTF_8);
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());
        System.setProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, protoDir.toString());
        System.setProperty(SystemPropertyKeys.PROTO_MAPPING_PATH, protoDir.toString());

        engine = new GameServerEngine();
        engine.getConfig().execute();
        engine.getMessageHandlerFactory().execute();
        transportManager = engine.getTransportManager();
        transportManager.execute();

        UdpNettyEngine udpEngine = (UdpNettyEngine) transportManager.getTransportEngines().get(0);
        udpSessionManager = udpEngine.getSessionManager();
        udpPort = udpEngine.getBoundPort();
        assertTrue("UDP 引擎必须绑到 OS 分配的端口，实际=" + udpPort, udpPort > 0);
    }

    @After
    public void stopEngine() {
        try {
            if (transportManager != null) {
                transportManager.rollback();
            }
            if (engine != null && engine.getMessageHandlerFactory() != null) {
                engine.getMessageHandlerFactory().rollback();
            }
        } finally {
            restore(SystemPropertyKeys.CONFIG_PATH, originalConfigPath);
            restore(SystemPropertyKeys.WORKSPACE_CONFIG_PATH, originalWorkspacePath);
            restore(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, originalProtoDescPath);
            restore(SystemPropertyKeys.PROTO_MAPPING_PATH, originalProtoMappingPath);
        }
    }

    @Test
    public void groDoesNotLoseOrMergeDatagrams() throws Exception {
        try (DatagramSocket client = new DatagramSocket()) {
            // 背靠背地发（不留间隔）：GRO 只在"同一批到达"时才聚合，留间隔就测不到它。
            // 20 个 5 字节数据报 = 100 字节，回环缓冲不会因此溢出。
            InetSocketAddress target = new InetSocketAddress("127.0.0.1", udpPort);
            for (int i = 0; i < DATAGRAMS; i++) {
                client.send(new DatagramPacket(HEARTBEAT, HEARTBEAT.length, target));
            }
        }

        long deadline = System.currentTimeMillis() + 5000L;
        while (udpSessionManager.droppedUnclaimedDatagrams() < DATAGRAMS
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L);
        }

        assertEquals("开了 udp.gro 之后，" + DATAGRAMS + " 个数据报必须仍是 " + DATAGRAMS
                        + " 条（若为 1，说明聚合结果被当成一个数据报交上来了 —— 上层会漏处理）",
                DATAGRAMS, udpSessionManager.droppedUnclaimedDatagrams());
        assertEquals("一个对端 = 一个会话（与 GRO 无关，守住不被顺手改坏）",
                1, udpSessionManager.getRegisteredSessionCount());
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
