package com.zyd.game.engine.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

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
import com.zyd.game.engine.transport.AbstractTransportEngine;
import com.zyd.game.engine.transport.TransportManager;

import io.netty.channel.epoll.Epoll;

/**
 * <b>端到端（仅 Linux/epoll）：{@code reusePort: true} 让两个端点绑同一个端口。</b>
 * <p>
 * 这条是 {@code udp.reusePort} 唯一能证明"真的生效"的用例 —— 其余断言（配置解析、
 * 没有 epoll 时启动失败、端口校验放行）都只是"配置层"，它们全绿也可能一个字节都没走到 socket。
 *
 * <p>
 * <b>在 Windows 上自动跳过</b>（{@code Assume.assumeTrue(Epoll.isAvailable())}）：
 * 没有 epoll 时 {@code reusePort: true} 本来就该启动失败，那是
 * {@code DatagramSocketOptionTest} 守的另一半。
 *
 * <p>
 * <b>它验什么</b>：
 * <ol>
 *   <li>两个 UDP 端点配<b>同一个端口</b> + {@code reusePort: true} → <b>都绑成功</b>
 *       （没有 SO_REUSEPORT 时第二个 bind 会抛 {@code Address already in use}）；</li>
 *   <li>两个引擎报的 {@code getBoundPort()} 都等于配置里那个端口（不是各自分配了别的端口）；</li>
 *   <li>客户端往那个端口发一个数据报 → <b>其中一个</b>引擎真的收到了（建出会话）。
 *       这一条证明绑定不是"看起来成功"。</li>
 * </ol>
 *
 * <p>
 * <b>不验什么</b>：内核按四元组分流的<b>均衡性</b>（那是压测的事，见
 * {@code windowbench} 的多端点对照）；也不验"两个 Channel 各自跑在自己的 EventLoop 上"的吞吐收益。
 */
public class UdpReusePortBindTest {

    private String originalConfigPath;
    private String originalWorkspacePath;
    private String originalProtoDescPath;
    private String originalProtoMappingPath;

    private GameServerEngine engine;
    private TransportManager transportManager;
    private int sharedPort;

    @Before
    public void startTwoUdpEnginesOnOnePort() throws Throwable {
        Assume.assumeTrue("只在 Linux/epoll 上可验：没有 epoll 时 reusePort 本来就该启动失败"
                + "（那一半由 DatagramSocketOptionTest 守）", Epoll.isAvailable());

        sharedPort = findFreeUdpPort();

        originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
        originalWorkspacePath = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
        originalProtoDescPath = System.getProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
        originalProtoMappingPath = System.getProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);

        Path baseDir = Files.createTempDirectory("engine-reuseport-base");
        Path workspaceDir = Files.createTempDirectory("engine-reuseport-workspace");
        Path protoDir = Files.createTempDirectory("engine-reuseport-proto");
        CmdWireFixture.write(protoDir);
        Files.writeString(baseDir.resolve("engine.yaml"), String.join("\n",
                "host: \"127.0.0.1\"",
                "tcpServerPort: 0",
                "tcpInByteNumLimit: 4096",
                ""), StandardCharsets.UTF_8);
        Files.writeString(baseDir.resolve("transport.yaml"), String.join("\n",
                "transportEngines:",
                "  - className: \"" + UdpNettyEngine.class.getName() + "\"",
                "    port: " + sharedPort,
                "    udp:",
                "      maxDatagramBytes: 8192",
                "      reusePort: true",
                "  - className: \"" + UdpNettyEngine.class.getName() + "\"",
                "    port: " + sharedPort,
                "    udp:",
                "      maxDatagramBytes: 8192",
                "      reusePort: true",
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
    }

    @After
    public void stopEngines() {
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
    public void twoUdpEnginesBindTheSamePortAndReceiveTraffic() throws Exception {
        assertEquals("两个端点都必须建出来", 2, transportManager.getTransportEngines().size());
        for (AbstractTransportEngine engineUnderTest : transportManager.getTransportEngines()) {
            assertEquals("两个引擎必须绑在配置里那个共享端口上（没有 SO_REUSEPORT 时第二个 bind 会失败）",
                    sharedPort, engineUnderTest.getBoundPort());
        }

        // 真的发一个数据报：证明"绑成功"不是假象（例如端口其实没打开）。
        // 心跳不需要认领就能建会话（认领管的是业务消息），所以这里只断言"建出了会话"。
        byte[] heartbeat = new byte[] {0, 0, 0, 1, 1};
        try (DatagramSocket client = new DatagramSocket()) {
            client.setSoTimeout(2000);
            client.send(new java.net.DatagramPacket(heartbeat, heartbeat.length,
                    new InetSocketAddress("127.0.0.1", sharedPort)));
            long deadline = System.currentTimeMillis() + 5000L;
            while (transportManager.getRegisteredSessionCount() == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L);
            }
        }
        assertTrue("发到共享端口的数据报必须被其中某个引擎收到（否则绑定是假的）",
                transportManager.getRegisteredSessionCount() >= 1);
    }

    /**
     * 找一个空闲的 UDP 端口：绑 0 让 OS 分配，读到端口号后立刻关掉。
     * <p>
     * 存在"关掉到真正使用之间被别人占用"的极小窗口 —— 与其它用例用 {@code port: 0}
     * 不冲突（它们从不指定具体端口），所以实际风险可忽略。
     */
    private static int findFreeUdpPort() throws Exception {
        try (DatagramSocket probe = new DatagramSocket(0)) {
            probe.setReuseAddress(true);
            return probe.getLocalPort();
        }
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
