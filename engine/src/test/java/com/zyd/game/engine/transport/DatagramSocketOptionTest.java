package com.zyd.game.engine.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.Assume;
import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.config.EngineConfigYaml;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.transport.kcp.KcpNettyEngine;
import com.zyd.game.engine.transport.udp.UdpNettyEngine;

import io.netty.channel.epoll.Epoll;

/**
 * Linux-only 的三个 socket 能力：{@code SO_REUSEPORT} / {@code UDP_GRO} /（epoll 自带的
 * {@code recvmmsg}-{@code sendmmsg}）。
 *
 * <h2>本用例能断言什么、不能断言什么</h2>
 * <ul>
 *   <li><b>能</b>：配置了这些选项但<b>跑不上 epoll</b> 时，启动必须<b>失败</b>并点名键与端点 ——
 *       这正是"配了必须生效，绝不静默退回"那条红线的落地。这一条在 Windows 上就能验（本机必然没有 epoll）；</li>
 *   <li><b>能</b>：端口冲突校验与 {@code reusePort} 的配合（{@link TransportManager#checkPorts} 是纯函数，
 *       不碰网络，任何平台都能断言）；</li>
 *   <li><b>不能</b>：{@code SO_REUSEPORT} / {@code UDP_GRO} <b>真的生效</b>（同端口绑两条 Channel、
 *       一次读收到多个数据报）。那需要 Linux + epoll 原生库，见本类末尾的"Linux 上要补的验证"。</li>
 * </ul>
 *
 * <h2>Linux 上要补的验证（写在这里，免得下次以为"没测"是漏了）</h2>
 * <ol>
 *   <li>两个 {@code UdpNettyEngine} 端点配<b>同一端口</b> + {@code reusePort: true} → 两个都绑成功，
 *       且客户端发到该端口的数据报被分到其中一条（用 {@code UdpTransportRoundTripTest} 的形状改）；</li>
 *   <li>{@code gro: true} 时，连续发 N 个小数据报 → 服务端仍逐条收到 N 条（GRO 不能让"一个数据报一条消息"失效）；</li>
 *   <li>对比开/关 {@code reusePort} 的单端点吞吐（预期开之后能靠多 Channel 摊到多核）。</li>
 * </ol>
 */
public class DatagramSocketOptionTest {

    /**
     * 配置了 {@code udp.reusePort} 但本机没有 epoll → <b>启动失败</b>，报错点名键与端点。
     * <p>
     * 判据：静默忽略会让"我开了 reusePort"变成一句假前提，而表现只是"还是只有一个线程在收"。
     */
    @Test
    public void udpReusePortWithoutEpollFailsStartup() throws Throwable {
        Assume.assumeFalse("本机有 epoll（Linux），这条反例不适用；改跑本类末尾的 Linux 验证", Epoll.isAvailable());

        String message = startupFailureMessage(udpEndpointYaml("reusePort: true"));

        assertTrue("必须点名 udp.reusePort，实际：" + message, message.contains("udp.reusePort"));
        assertTrue("必须点名是哪个端点，实际：" + message, message.contains("transportEngines[0]"));
        assertTrue("必须说清它本该带来什么（否则读者不知道删掉损失了什么），实际：" + message,
                message.contains("多核"));
        assertTrue("必须带出取不到 epoll 的原因，实际：" + message, message.contains("epoll"));
    }

    /** 配置了 {@code udp.gro} 但没有 epoll → 同样启动失败。 */
    @Test
    public void udpGroWithoutEpollFailsStartup() throws Throwable {
        Assume.assumeFalse("本机有 epoll（Linux）", Epoll.isAvailable());

        String message = startupFailureMessage(udpEndpointYaml("gro: true"));

        assertTrue("必须点名 udp.gro，实际：" + message, message.contains("udp.gro"));
        assertTrue("必须说清它本该带来什么，实际：" + message, message.contains("syscall"));
    }

    /** 配置了 {@code kcp.reusePort} 但没有 epoll → 同样启动失败。 */
    @Test
    public void kcpReusePortWithoutEpollFailsStartup() throws Throwable {
        Assume.assumeFalse("本机有 epoll（Linux）", Epoll.isAvailable());

        String yaml = String.join("\n",
                "transportEngines:",
                "  - className: \"" + KcpNettyEngine.class.getName() + "\"",
                "    port: 61240",
                "    kcp:",
                "      reusePort: true",
                "");

        String message = startupFailureMessage(yaml);

        assertTrue("必须点名 kcp.reusePort，实际：" + message, message.contains("kcp.reusePort"));
    }

    /** 不配这些选项时一切照旧（不因为"多了一个开关"而改变默认行为）。 */
    @Test
    public void optionsAreOffByDefault() throws Throwable {
        List<AbstractTransportEngine> engines = createEngines(udpEndpointYaml(""));

        assertEquals(1, engines.size());
        assertTrue("默认必须建出 UDP 引擎", engines.get(0) instanceof UdpNettyEngine);
    }

    // ===================== 端口校验（纯函数，任何平台可断言） =====================

    /**
     * 两个端点同端口、<b>都没写</b> reusePort → 拒绝。
     * <p>
     * 这是原来的行为，守住不回退：同端口没有 SO_REUSEPORT 就是"两个引擎抢一个端口"。
     */
    @Test
    public void samePortWithoutReusePortIsRejected() {
        List<EngineConfigYaml.TransportEngineConfigYaml> configured = new ArrayList<>();
        configured.add(endpoint(61241, null, null));
        configured.add(endpoint(61241, null, null));

        try {
            TransportManager.checkPorts(configured);
            fail("同端口且都没声明 reusePort 时必须拒绝");
        } catch (IllegalStateException expected) {
            assertTrue("报错要点名是第几项与第几项冲突，实际：" + expected.getMessage(),
                    expected.getMessage().contains("transportEngines[1]")
                            && expected.getMessage().contains("transportEngines[0]"));
            assertTrue("报错要给出 escape hatch（reusePort），实际：" + expected.getMessage(),
                    expected.getMessage().contains("reusePort"));
        }
    }

    /**
     * 两个端点同端口、<b>都</b>写了 {@code udp.reusePort} → <b>放行</b>。
     * <p>
     * 这条是"同端口多 Channel"能配出来的前提。它在任何平台都能断言，因为
     * {@link TransportManager#checkPorts} 是纯函数 —— "能不能真的绑上"由 Linux 上的端到端验证负责。
     */
    @Test
    public void samePortWithReusePortOnBothEndpointsIsAllowed() {
        List<EngineConfigYaml.TransportEngineConfigYaml> configured = new ArrayList<>();
        configured.add(endpoint(61242, Boolean.TRUE, null));
        configured.add(endpoint(61242, Boolean.TRUE, null));

        TransportManager.checkPorts(configured);
    }

    /**
     * 只有一个写了 {@code reusePort} → <b>仍然拒绝</b>。
     * <p>
     * 判据：{@code SO_REUSEPORT} 要求<b>参与同端口的每个 socket</b> 都设上；只设一个的后果是
     * 第二个 bind 直接失败（{@code Address already in use}），而那时报错指向网络层。
     */
    @Test
    public void samePortWithReusePortOnOneEndpointOnlyIsRejected() {
        List<EngineConfigYaml.TransportEngineConfigYaml> configured = new ArrayList<>();
        configured.add(endpoint(61243, Boolean.TRUE, null));
        configured.add(endpoint(61243, null, null));

        try {
            TransportManager.checkPorts(configured);
            fail("只有一个端点声明 reusePort 时必须拒绝");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("61243"));
        }
    }

    /** {@code port: 0}（让 OS 分配）不参与冲突判定：两个 0 是合法的。 */
    @Test
    public void portZeroNeverCollides() {
        List<EngineConfigYaml.TransportEngineConfigYaml> configured = new ArrayList<>();
        configured.add(endpoint(0, null, null));
        configured.add(endpoint(0, null, null));

        TransportManager.checkPorts(configured);
    }

    // ===================== 测试样例 =====================

    /**
     * 一个 UDP 端点的 {@code transport.yaml}。
     * <p>
     * {@code extraUdpLines} 是 {@code udp:} 下的<b>额外键</b>（每行不带缩进，本方法统一加 6 空格）。
     * <b>为什么统一缩进</b>：第一版让调用方自己写缩进，结果 {@code reusePort} 落在了
     * {@code udp:} 的同级 —— 那会被"未知键 → 启动失败"挡下来，报错指向 endpoint 层，
     * 与"没有 epoll"完全不是一件事（用例当时红了三条，全是测试样例的锅）。
     * <p>
     * {@code maxDatagramBytes} 写 8192：自动值是 {@code 4 + tcpInByteNumLimit}，
     * 写小了会被"小于自动值必然截断"挡下来。
     */
    private static String udpEndpointYaml(String extraUdpLines) {
        StringBuilder yaml = new StringBuilder();
        yaml.append("transportEngines:\n");
        yaml.append("  - className: \"").append(UdpNettyEngine.class.getName()).append("\"\n");
        yaml.append("    port: 61239\n");
        yaml.append("    udp:\n");
        yaml.append("      maxDatagramBytes: 8192\n");
        for (String line : extraUdpLines.split("\n")) {
            if (!line.isBlank()) {
                yaml.append("      ").append(line.trim()).append('\n');
            }
        }
        return yaml.toString();
    }

    private static EngineConfigYaml.TransportEngineConfigYaml endpoint(Integer port, Boolean udpReusePort,
            Boolean kcpReusePort) {
        EngineConfigYaml.TransportEngineConfigYaml entry = new EngineConfigYaml.TransportEngineConfigYaml();
        entry.setPort(port);
        if (udpReusePort != null) {
            com.zyd.game.engine.transport.udp.UdpConfig udp = new com.zyd.game.engine.transport.udp.UdpConfig();
            udp.setReusePort(udpReusePort);
            entry.setUdp(udp);
        }
        if (kcpReusePort != null) {
            com.zyd.game.engine.transport.kcp.KcpConfig kcp = new com.zyd.game.engine.transport.kcp.KcpConfig();
            kcp.setReusePort(kcpReusePort);
            entry.setKcp(kcp);
        }
        return entry;
    }

    /**
     * 起一个"只加载配置、不启动"的引擎并返回建引擎时的失败消息。
     * <p>
     * 不调 {@code engine.start()}：那会绑端口、起 Netty；这里只需要"配置 → 引擎列表"这一跳。
     */
    private static String startupFailureMessage(String transportYaml) throws Throwable {
        try {
            createEngines(transportYaml);
        } catch (IllegalStateException expected) {
            return expected.getMessage();
        }
        throw new AssertionError("配置了 Linux-only 选项却没有 epoll 时必须启动失败，但引擎建出来了");
    }

    private static List<AbstractTransportEngine> createEngines(String transportYaml) throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-sockopt-base");
        Path workspaceDir = Files.createTempDirectory("engine-sockopt-workspace");
        Files.writeString(baseDir.resolve("transport.yaml"), transportYaml, StandardCharsets.UTF_8);
        Files.writeString(baseDir.resolve("engine.yaml"), "tcpInByteNumLimit: 4096\n", StandardCharsets.UTF_8);
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());
        GameServerEngine engine = new GameServerEngine();
        engine.getConfig().execute();
        return TransportManager.createTransportEngines(engine);
    }
}
