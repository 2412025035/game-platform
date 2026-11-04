package com.zyd.game.windowbench.tools;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <b>UDP 丢包代理</b>：按比例丢弃数据报，把"真实网络会丢包"这件事搬进回环实验。
 *
 * <h2>为什么需要它（2026-10-15）</h2>
 * 回环上裸 UDP 与 TCP 的表现几乎一样（实测单连接 40us vs 36us，见
 * {@code RunOwnEngineBaseline} 的 §十一·二）—— 因为回环<b>不丢包、不排队</b>。
 * 而 UDP 的全部价值与代价都在丢包上：不重传是它快的原因，也是它丢消息的原因。
 * 所以"UDP 值不值"这个问题在回环上<b>问不出来</b>，必须注入丢包。
 *
 * <h2>为什么只代理 UDP，不代理 TCP</h2>
 * <b>应用层丢包对两者不是同一件事</b>：UDP 上丢掉一个数据报 = 网络丢了一个包（语义一致，
 * 上层看到的就是"没收到"）；而 TCP 上丢掉一段字节 = <b>破坏字节流</b>（上层看到的是协议错误，
 * 不是"网络丢包"），因为 TCP 的重传是内核的事、在应用层下方。要模拟 TCP 丢包只能在内核/IP 层
 * （Linux {@code netem}、Windows 的防火墙丢包规则），不在本工具范围内。
 * 所以本代理的结论只对 UDP 成立 —— 这也意味着"UDP vs TCP 在丢包下谁更好"这个问题
 * 仍然需要 netem 才能完整回答（见模块文档 §十一·三）。
 *
 * <h2>怎么工作（NAT 风格，每个客户端一条独立通道）</h2>
 * <pre>
 * 压测端 32 条连接 ──► 代理监听端口 ──► 每个客户端一个专属 socket ──► 引擎端点
 * </pre>
 * <b>为什么每个客户端要一个专属 socket</b>：引擎按数据报的<b>源地址</b>索引会话，
 * 若所有客户端都从代理的同一个端口发出，服务端会把他们算成<b>一个</b>会话 ——
 * 那样测出来的既不是并发、也不是"丢包下的多玩家"。专属 socket 让每个客户端在引擎侧
 * 都是独立对端（与直连时一一对应），代价是每客户端一个线程 + 一个端口。
 *
 * <h2>丢包序列是<b>可嵌套</b>的（对比实验的前提）</h2>
 * 每个通道的 {@link Random} 种子只由 {@code seed + 客户端端口} 决定，<b>不含丢包率</b> ——
 * 于是"1% 丢的包"是"5% 丢的包"的子集。这样跨档位对比时，差异只来自"多丢了哪些包"，
 * 而不是"换了一批随机数"。
 *
 * <h2>并发约定</h2>
 * 监听线程（客户端 → 引擎）+ 每通道一个回程线程（引擎 → 客户端）；计数用 {@link AtomicLong}，
 * 通道表用 {@link ConcurrentHashMap}。{@code DatagramSocket} 的 {@code send} 是线程安全的
 * （{@link #forwardedToClient()} 的发送发生在回程线程，而监听线程只做 {@code receive}）。
 * {@link #close()} 幂等。
 */
public final class UdpLossProxy implements AutoCloseable {

    /**
     * 单个数据报的缓冲上限：要装下"最大合法帧"（4 + 65536，与引擎侧的自动值同口径）。
     * <p>
     * 设小了会让大响应在代理这里被静默截断 —— 现象是"经代理就丢大消息、直连却正常"。
     */
    private static final int BUFFER_BYTES = 4 + 65536;

    /**
     * 监听 socket 的接收缓冲（字节）。理由见构造器里的注释：
     * 默认值在 Linux 上只能缓冲约 260 个数据报，客户端一突发就会让<b>内核替我们丢包</b>，
     * 而那种丢包不计入 {@link #measuredLossPercent()} —— 丢包率这个"自变量"就失真了。
     */
    private static final int LISTENER_RCVBUF_BYTES = 4 * 1024 * 1024;

    private final DatagramSocket listener;
    private final InetSocketAddress target;
    private final double lossPercent;
    private final long seed;
    private final Map<InetSocketAddress, ClientLink> links = new ConcurrentHashMap<>();
    private final List<Thread> threads = new ArrayList<>();
    private final AtomicLong forwardedToTarget = new AtomicLong();
    private final AtomicLong forwardedToClient = new AtomicLong();
    private final AtomicLong droppedToTarget = new AtomicLong();
    private final AtomicLong droppedToClient = new AtomicLong();
    private volatile boolean closed;

    /**
     * 起一个代理：监听 {@code listenPort}，把数据报转发到 {@code target}，并按
     * {@code lossPercent} 双向丢弃。
     *
     * @param listenPort  监听端口；{@code 0} = 由 OS 分配（压测端用这个，避免与别的用例抢端口）
     * @param target      真正的引擎端点
     * @param lossPercent 双向丢包率（0~100）；{@code 0} = 只转发不丢（用来量"代理本身的开销"）
     * @param seed        丢包序列种子（同一 seed + 同一客户端端口 = 同一序列）
     */
    public static UdpLossProxy start(int listenPort, InetSocketAddress target, double lossPercent, long seed)
            throws IOException {
        if (lossPercent < 0 || lossPercent >= 100) {
            throw new IllegalArgumentException("丢包率必须在 [0,100) 之间，收到 " + lossPercent);
        }
        return new UdpLossProxy(listenPort, target, lossPercent, seed);
    }

    private UdpLossProxy(int listenPort, InetSocketAddress target, double lossPercent, long seed)
            throws IOException {
        this.target = target;
        this.lossPercent = lossPercent;
        this.seed = seed;
        this.listener = new DatagramSocket(new InetSocketAddress("127.0.0.1", listenPort));
        // 【必须显式放大接收缓冲】（2026-10-27 在 Linux 上实测踩到）
        // 触发条件：客户端**不等回包**地连发一大批数据报（本模块的 `UdpLossProxyTest` 一次发 2000 个）。
        // 后果：Linux 的默认 rmem 约 212KB，而内核按 truesize（约 768B/数据报）计账 ——
        // 约 260 个就满；单线程的 accept 循环每包两次 syscall，追不上突发，
        // 于是**内核替我们丢包**。而 `measuredLossPercent()` 只统计"按策略丢的"，
        // 看不到内核丢的 —— 报告会写"丢 5%"，实际远高于 5%。
        // 这直接违反本工具的存在意义：丢包率是压测的**自变量**，它必须是配置的那个值。
        // Windows 上默认缓冲的计账方式不同，所以这个问题在 Windows 上一直没暴露。
        // 4MB 的依据：本模块压测端的默认在途量是百级，2000 个 10 字节的突发也只是 ~1.5MB。
        this.listener.setReceiveBufferSize(LISTENER_RCVBUF_BYTES);
        Thread accept = new Thread(this::pumpClientToTarget, "udp-loss-proxy-accept");
        accept.setDaemon(true);
        threads.add(accept);
        accept.start();
    }

    /** 代理的监听端口（客户端要连的那个）。 */
    public int port() {
        return listener.getLocalPort();
    }

    /** 已转发到引擎的数据报数（客户端 → 引擎）。 */
    public long forwardedToTarget() {
        return forwardedToTarget.get();
    }

    /** 已转发回客户端的数据报数（引擎 → 客户端）。 */
    public long forwardedToClient() {
        return forwardedToClient.get();
    }

    /** 客户端 → 引擎 方向被丢弃的数据报数。 */
    public long droppedToTarget() {
        return droppedToTarget.get();
    }

    /** 引擎 → 客户端 方向被丢弃的数据报数。 */
    public long droppedToClient() {
        return droppedToClient.get();
    }

    /** 实测丢包率（两个方向合计，百分比）——用来核对"配置的丢包率真的生效了"。 */
    public double measuredLossPercent() {
        long forwarded = forwardedToTarget.get() + forwardedToClient.get();
        long dropped = droppedToTarget.get() + droppedToClient.get();
        long total = forwarded + dropped;
        return total == 0 ? 0.0 : dropped * 100.0 / total;
    }

    /** 已建立的客户端通道数（= 代理侧看到的"对端数"，用来核对客户端数对得上）。 */
    public int clientLinks() {
        return links.size();
    }

    private void pumpClientToTarget() {
        byte[] buffer = new byte[BUFFER_BYTES];
        while (!closed) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                listener.receive(packet);
            } catch (IOException e) {
                // 关闭时 receive 会抛（socket 已关）：这是正常退出路径，不是错误。
                if (closed) {
                    return;
                }
                continue;
            }
            InetSocketAddress client = (InetSocketAddress) packet.getSocketAddress();
            ClientLink link;
            try {
                link = links.computeIfAbsent(client, addr -> {
                    try {
                        return new ClientLink(addr, threads);
                    } catch (IOException e) {
                        throw new IllegalStateException("为客户端 " + addr + " 建通道失败", e);
                    }
                });
            } catch (IllegalStateException e) {
                continue;
            }
            if (link.shouldDrop()) {
                droppedToTarget.incrementAndGet();
                continue;
            }
            try {
                link.sendToTarget(packet.getData(), packet.getOffset(), packet.getLength());
                forwardedToTarget.incrementAndGet();
            } catch (IOException e) {
                // 通道已关（正在收尾）：忽略，下一次循环会因 closed 退出。
            }
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        listener.close();
        for (ClientLink link : links.values()) {
            link.close();
        }
        for (Thread thread : threads) {
            try {
                thread.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** 一个客户端在代理侧的专属通道：一个专属 socket（= 引擎眼里的一个对端）+ 一个回程线程。 */
    private final class ClientLink {

        private final DatagramSocket socket;
        private final InetSocketAddress clientAddress;
        private final Random random;

        ClientLink(InetSocketAddress clientAddress, List<Thread> threadSink) throws IOException {
            this.clientAddress = clientAddress;
            this.socket = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
            // 种子不含丢包率：这样"1% 丢的包"是"5% 丢的包"的子集，跨档位可比（见类注释）。
            this.random = new Random(seed + clientAddress.getPort());
            Thread reply = new Thread(this::pumpTargetToClient, "udp-loss-proxy-reply-" + socket.getLocalPort());
            reply.setDaemon(true);
            threadSink.add(reply);
            reply.start();
        }

        boolean shouldDrop() {
            return random.nextDouble() * 100.0 < lossPercent;
        }

        void sendToTarget(byte[] data, int offset, int length) throws IOException {
            socket.send(new DatagramPacket(data, offset, length, target));
        }

        private void pumpTargetToClient() {
            byte[] buffer = new byte[BUFFER_BYTES];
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
                if (shouldDrop()) {
                    droppedToClient.incrementAndGet();
                    continue;
                }
                try {
                    listener.send(new DatagramPacket(packet.getData(), packet.getOffset(), packet.getLength(),
                            clientAddress));
                    forwardedToClient.incrementAndGet();
                } catch (IOException e) {
                    return;
                }
            }
        }

        void close() {
            socket.close();
        }
    }
}
