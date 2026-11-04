package com.zyd.game.engine.transport;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.net.InetSocketAddress;

import org.junit.Test;

/**
 * 启动期检查单之一：<b>绑定失败必须指名端点、地址，并给出可照做的排查命令</b>。
 *
 * <h2>为什么这条值得一个用例</h2>
 * "端口被占用"是上线最常见的启动失败，而 Netty 抛的是
 * {@code BindException: Address already in use: bind} —— 不含端点、不含端口。
 * 多端点配置（TCP + WS + UDP + KCP）时，读日志的人得自己把地址对回配置项；
 * 本仓库还额外有"配了 {@code transportEngines} 时 {@code tcpServerPort} 不生效"这条坑，
 * 于是"改错地方"的概率很高。
 *
 * <p>
 * 用例直接测<b>纯函数</b> {@link AbstractTransportEngine#bindFailureMessage(String, InetSocketAddress)}：
 * 不必真的制造端口冲突（那要绑真实端口、在 CI 上还会偶发），
 * 而要守的只是"消息里有没有这四样东西"。
 *
 * <h2>并发约定</h2>
 * 纯函数，无共享状态；JUnit 默认单线程。
 */
public class BindFailureMessageTest {

    private static final InetSocketAddress ADDRESS = new InetSocketAddress("0.0.0.0", 61234);

    @Test
    public void messageNamesTheEndpointLabel() {
        String message = AbstractTransportEngine.bindFailureMessage("TCPNettyEngine", ADDRESS);
        assertTrue("必须指名端点（多端点时靠它定位是哪一个）：" + message,
                message.contains("TCPNettyEngine"));
    }

    @Test
    public void messageCarriesTheAddressAndPort() {
        String message = AbstractTransportEngine.bindFailureMessage("UdpNettyEngine", ADDRESS);
        assertTrue("必须带上实际尝试绑定的地址：" + message, message.contains("0.0.0.0:61234"));
        assertTrue("排查命令里必须带端口号（复制即可执行）：" + message, message.contains(":61234"));
    }

    @Test
    public void messageGivesRunnableCommandsForBothPlatforms() {
        String message = AbstractTransportEngine.bindFailureMessage("TCPNettyEngine", ADDRESS);
        assertTrue("Windows 上要能直接复制执行：" + message, message.contains("netstat -ano"));
        assertTrue("Linux 上要能直接复制执行：" + message, message.contains("ss -ltnp"));
    }

    @Test
    public void messageMentionsTheTcpServerPortTrap() {
        String message = AbstractTransportEngine.bindFailureMessage("TCPNettyEngine", ADDRESS);
        assertTrue("必须提醒「改了 tcpServerPort 也没用」（配了 transportEngines 时它不生效）：" + message,
                message.contains("tcpServerPort"));
        assertTrue("必须指明真正的端口键是 transportEngines[].port：" + message,
                message.contains("transportEngines[].port"));
    }

    @Test
    public void messageToleratesUnknownAddress() {
        String message = AbstractTransportEngine.bindFailureMessage("TCPNettyEngine", null);
        assertFalse("地址为 null 时也不能抛（异常路径里再抛异常会让原始原因丢失）", message.isBlank());
        assertTrue("至少要能看出是哪个端点：" + message, message.contains("TCPNettyEngine"));
    }
}
