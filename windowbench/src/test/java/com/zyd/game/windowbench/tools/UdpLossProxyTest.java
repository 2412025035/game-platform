package com.zyd.game.windowbench.tools;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

/**
 * {@link UdpLossProxy} 的三条判据：<b>双向转发 + 对端一一对应</b>、<b>丢包率真的生效</b>、
 * <b>关闭幂等且真的停转</b>。
 *
 * <h2>为什么"对端一一对应"必须是第一条</h2>
 * 引擎按数据报的<b>源地址</b>索引会话（见 {@code UdpSessionManager}）。代理若让所有客户端都从
 * 同一个端口发出，服务端会把 N 个玩家算成<b>一个</b>会话 —— 那时压出来的既不是并发、
 * 也不是"丢包下的多玩家"，而是一个没有任何现实对应的数字。所以代理给每个客户端分配
 * <b>专属 socket</b>，本用例用"服务端看到的源地址两两不同"来守住它。
 *
 * <h2>为什么用"裸回显服务端"而不是真引擎</h2>
 * 这三条测的是<b>代理本身</b>（转发、丢包、关闭），与引擎的会话模型无关 ——
 * 用裸 {@link DatagramSocket} 回显即可，跑一次不到一秒，也不必起引擎（起停一次约 4 秒）。
 * "代理 + 真引擎"的组合由 {@code RunOwnEngineBaseline --loss=...} 的实测覆盖。
 *
 * <h2>为什么不构造真实帧格式</h2>
 * 代理<b>不解析内容</b>，只搬运字节 —— 所以用例发任意字节、回显后逐字节比对即可。
 * 这样"代理坏了"与"帧格式写错了"不会混在一起。
 *
 * <h2>敏感性验证（1:1，实测）</h2>
 * <ul>
 * <li>{@code ClientLink} 改成"所有客户端共用一个 socket"（不按客户端建通道）→
 * {@link #forwardsBothDirectionsAndKeepsOneEndpointPerClient} 失败
 * （服务端看到的两个源地址相同）；</li>
 * <li>{@code shouldDrop()} 恒返回 {@code false} → {@link #dropsAboutTheConfiguredShare} 失败
 * （配置 5% 却一个都不丢）；</li>
 * <li>{@code close()} 不关 {@code listener} → {@link #closeIsIdempotentAndStopsForwarding} 失败
 * （关掉之后还能转发）。</li>
 * </ul>
 *
 * <h2>并发约定</h2>
 * JUnit 默认单线程；代理与回显服务端各自起守护线程，用例在 {@code finally} 里关闭它们。
 * 丢包率是<b>统计断言</b>（用固定种子 → 同一进程内可复现，但断言语义仍是"落在合理区间"）。
 */
public class UdpLossProxyTest {

    /** 丢包率断言的样本量：够大才谈得上"约等于"，又不至于让用例变慢。 */
    private static final int LOSS_SAMPLE = 2000;

    /** 固定种子：同一进程内丢包序列可复现（跨运行仍随机，因为客户端端口每次不同）。 */
    private static final long SEED = 20261015L;

    /**
     * <b>双向转发 + 每个客户端在服务端眼里是独立对端</b>。
     * <p>
     * 一条用例守两件事：① 回程要能回到<b>正确的</b>客户端（转发方向搞反时表现为"收不到回显"）；
     * ② 两个客户端在服务端看到的源地址必须<b>不同</b>（否则多玩家会被算成一个会话）。
     */
    @Test
    public void forwardsBothDirectionsAndKeepsOneEndpointPerClient() throws Exception {
        EchoServer server = new EchoServer();
        UdpLossProxy proxy = UdpLossProxy.start(0, new InetSocketAddress("127.0.0.1", server.port()), 0, SEED);
        DatagramSocket first = newClient();
        DatagramSocket second = newClient();
        try {
            byte[] firstPayload = "client-one".getBytes(StandardCharsets.UTF_8);
            byte[] secondPayload = "client-two".getBytes(StandardCharsets.UTF_8);

            first.send(new DatagramPacket(firstPayload, firstPayload.length, loopback(proxy.port())));
            assertArrayEquals("第一个客户端必须收到自己的回显", firstPayload, receive(first));

            second.send(new DatagramPacket(secondPayload, secondPayload.length, loopback(proxy.port())));
            assertArrayEquals("第二个客户端必须收到自己的回显（回程不能串到别人身上）",
                    secondPayload, receive(second));

            assertEquals("两个客户端在服务端眼里必须是两个对端（否则多玩家会被算成一个会话）",
                    2, server.peers().size());
            assertTrue("代理必须两个方向都在转发：服务端收到 "
                    + server.received() + " 个、回程转发 " + proxy.forwardedToClient() + " 个",
                    server.received() >= 2 && proxy.forwardedToClient() >= 2);
            assertEquals("客户端 → 引擎方向不该有丢弃（本用例丢包率是 0）", 0, proxy.droppedToTarget());
        } finally {
            first.close();
            second.close();
            proxy.close();
            server.close();
        }
    }

    /**
     * <b>配置的丢包率真的生效</b>：配 5% 时实测丢包率要落在 5% 附近（而不是 0 或 100）。
     * <p>
     * 这条是"丢包实验有意义"的前提：配置与实测不符时，后面的吞吐数字讲的是另一件事。
     * 用区间断言而不是精确值：丢包是概率事件，精确值会被样本量绑架。
     */
    @Test
    public void dropsAboutTheConfiguredShare() throws Exception {
        EchoServer server = new EchoServer();
        UdpLossProxy proxy = UdpLossProxy.start(0, new InetSocketAddress("127.0.0.1", server.port()), 5.0, SEED);
        DatagramSocket client = newClient();
        try {
            byte[] payload = "loss-probe".getBytes(StandardCharsets.UTF_8);
            for (int i = 0; i < LOSS_SAMPLE; i++) {
                client.send(new DatagramPacket(payload, payload.length, loopback(proxy.port())));
            }
            waitUntil("服务端收到大部分数据报", () -> server.received() > LOSS_SAMPLE * 0.8);

            double measured = proxy.measuredLossPercent();
            assertTrue("实测丢包率必须接近配置的 5%（实际 " + measured + "%）：配置与实测不符时，"
                    + "后面的吞吐数字讲的是另一件事", measured > 2.5 && measured < 8.0);
            assertTrue("服务端收到的数据报数必须少于发出的总数（丢包没生效？）：收到 "
                    + server.received() + " / 发出 " + LOSS_SAMPLE, server.received() < LOSS_SAMPLE);
            assertTrue("丢包数不该为 0：" + proxy.droppedToTarget(), proxy.droppedToTarget() > 0);
        } finally {
            client.close();
            proxy.close();
            server.close();
        }
    }

    /** 关闭幂等；关掉之后端口不再转发（否则"跑完一轮"之后代理还在悄悄占着端口）。 */
    @Test
    public void closeIsIdempotentAndStopsForwarding() throws Exception {
        EchoServer server = new EchoServer();
        UdpLossProxy proxy = UdpLossProxy.start(0, new InetSocketAddress("127.0.0.1", server.port()), 0, SEED);
        DatagramSocket client = newClient();
        int proxyPort = proxy.port();
        try {
            byte[] payload = "before-close".getBytes(StandardCharsets.UTF_8);
            client.send(new DatagramPacket(payload, payload.length, loopback(proxyPort)));
            assertArrayEquals("关闭前必须能正常往返", payload, receive(client));

            proxy.close();
            proxy.close();
            int receivedBefore = server.received();

            client.send(new DatagramPacket(payload, payload.length, loopback(proxyPort)));
            // 给监听线程一点时间（它已经因 socket 关闭而退出）：收到才算"还在转发"。
            Thread.sleep(200);
            assertEquals("关闭之后不能再转发（代理还在占着端口？）", receivedBefore, server.received());
        } finally {
            client.close();
            server.close();
        }
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private static InetSocketAddress loopback(int port) {
        return new InetSocketAddress("127.0.0.1", port);
    }

    private static DatagramSocket newClient() throws IOException {
        DatagramSocket socket = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
        socket.setSoTimeout(3000);
        return socket;
    }

    private static byte[] receive(DatagramSocket socket) throws IOException {
        byte[] buffer = new byte[1024];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        socket.receive(packet);
        byte[] copy = new byte[packet.getLength()];
        System.arraycopy(packet.getData(), packet.getOffset(), copy, 0, copy.length);
        return copy;
    }

    private static void waitUntil(String what, java.util.function.BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("等超时：" + what);
            }
            Thread.sleep(10);
        }
    }

    /**
     * 裸回显服务端：收到什么就原样回什么，并记下每个数据报的<b>源地址</b>。
     * <p>
     * 源地址集合就是"代理有没有让每个客户端保持独立对端"的判据（见类注释）。
     */
    private static final class EchoServer implements AutoCloseable {

        private final DatagramSocket socket;
        private final Set<InetSocketAddress> peers = ConcurrentHashMap.newKeySet();
        private final AtomicInteger received = new AtomicInteger();
        private volatile boolean closed;

        EchoServer() throws IOException {
            this.socket = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
            Thread thread = new Thread(this::pump, "udp-loss-proxy-test-echo");
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return socket.getLocalPort();
        }

        int received() {
            return received.get();
        }

        Set<InetSocketAddress> peers() {
            return peers;
        }

        private void pump() {
            byte[] buffer = new byte[1024];
            while (!closed) {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(packet);
                } catch (IOException e) {
                    if (closed) {
                        return;
                    }
                    continue;
                }
                received.incrementAndGet();
                peers.add((InetSocketAddress) packet.getSocketAddress());
                try {
                    socket.send(new DatagramPacket(packet.getData(), packet.getOffset(), packet.getLength(),
                            packet.getSocketAddress()));
                } catch (IOException e) {
                    return;
                }
            }
        }

        @Override
        public void close() {
            closed = true;
            socket.close();
        }
    }
}
