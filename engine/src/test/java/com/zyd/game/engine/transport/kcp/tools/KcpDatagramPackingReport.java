package com.zyd.game.engine.transport.kcp.tools;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.handler.EMessageHandler;
import com.zyd.game.engine.message.cmd.CmdWireFixture;
import com.zyd.game.engine.transport.TransportManager;
import com.zyd.game.engine.transport.kcp.KcpClock;
import com.zyd.game.engine.transport.kcp.KcpConnection;
import com.zyd.game.engine.transport.kcp.KcpNettyEngine;
import com.zyd.game.engine.transport.kcp.KcpParameters;
import com.zyd.game.engine.transport.kcp.KcpSessionImpl;
import com.zyd.game.engine.transport.kcp.KcpSessionManager;
import com.zyd.game.engine.transport.udp.UdpClaimProtocol;
import com.zyd.game.engine.transport.udp.UdpClaimRegistry;

/**
 * <b>诊断报告</b>：一个 KCP 数据报里<b>实际装了几个分段</b>，以及「每条消息一次 flush」这个现状
 * 到底浪费了多少次系统调用。
 *
 * <h2>为什么要有这个工具（它回答的是交接文件 §0.32.6 第 2 条的前提）</h2>
 * 交接文件里登记过一条待办：「{@code KcpOutput} 从『每段一次』改成『按包缓冲』，直接抬高单线程上限」。
 * 但同一份文件里也记着<b>两次合批实验都是负收益</b>（§0.33 / §0.34：单端点推送 61k → 37k → 55k 帧/秒）。
 * 动手改之前必须先弄清一件事：<b>现在每个数据报到底装了几段？</b>
 * 若已经是「一个数据报多个分段」，这条待办的前提就不成立；若确实一段一报，
 * 才谈得上「合并能省多少 syscall」。
 *
 * <p>
 * 本工具不改生产代码：它在真实引擎上跑真实数据报，在客户端侧按 KCP 头（24 字节）逐段解析，
 * 把「数据报数 / 分段数 / PUSH 与 ACK 的构成」打出来。头布局与 {@code Kcp#input} 一致
 * （小端：conv(4) cmd(1) frg(1) wnd(2) ts(4) sn(4) una(4) len(4)）。
 *
 * <h2>四个场景（分别对应一个判据）</h2>
 * <ul>
 * <li><b>A 引擎串行 pingpong</b>：一次一条请求、等响应。这是「每条消息一个 EventLoop 任务」的形态，
 * 也是压测端 {@code --mode=pingpong} 与生产里的请求-响应形态；</li>
 * <li><b>B 引擎突发 N 条</b>：不等响应连发 N 条，服务端会连续投递 N 个发送任务。
 * 这是广播推送（{@code --mode=broadcast}）的同形负载 —— 同一个会话的多次发送都在同一条
 * EventLoop 上排队；</li>
 * <li><b>C 裸 KCP 连接：N 条消息一次 flush</b>：这是「按包缓冲」在协议层能做到的上限
 * （不经过引擎的投递逻辑）；</li>
 * <li><b>D 裸 KCP 连接：收 N 个数据报后 flush 一次</b>：ACK 侧同样的合并上限。</li>
 * </ul>
 *
 * <h2>怎么读</h2>
 * 判据只有一条：<b>数据报数 ≈ 消息数</b>就说明现状是「一消息一报」（每消息一次 syscall）；
 * 若 A/B 的数据报数已经远小于消息数，说明 KCP 已经在合并，那条待办要重新表述。
 * 注意「分段数」里含 ACK：引擎响应时会把「刚收到的那条请求的 ACK」捎带出去，
 * 所以一个响应数据报正常是 2 段（1 PUSH + 1 ACK），这不等于合并了两条业务消息。
 *
 * <h2>为什么直写 {@code System.out}</h2>
 * 这是<b>报告出口</b>（仓库约定的例外之一）：结论要能重定向存档、能被 grep。
 * 同时支持 {@code --out=} 显式落盘（UTF-8 无 BOM），避免 PowerShell 重定向写成 UTF-16。
 *
 * <h2>用法</h2>
 * <pre>
 * java -cp &lt;engine 的 test classpath&gt; \
 *      com.zyd.game.engine.transport.kcp.tools.KcpDatagramPackingReport \
 *      [--pingpong=200] [--burst=50] [--out=packing.tsv]
 * </pre>
 *
 * <h2>并发约定</h2>
 * 单线程：引擎在自己的 EventLoop 上跑，客户端在这个线程上阻塞收发。
 * 与 {@code KcpTransportRoundTripTest} 同一套测试样例，只是多了计数。
 */
public final class KcpDatagramPackingReport {

    /** KCP 分段头固定 24 字节（与 {@code Kcp.OVERHEAD} 一致）。 */
    private static final int SEGMENT_HEADER_BYTES = 24;

    private static final int CMD_PUSH = 81;
    private static final int CMD_ACK = 82;

    private static final byte PING_PONG = EMessageHandler.PING_PONG.type;

    /** 心跳帧：4 字节长度前缀 + 1 字节类型（与压测端 64B 帧同量级，结论不依赖具体大小）。 */
    private static final byte[] PING_FRAME = {0, 0, 0, 1, PING_PONG};

    private static final int WAIT_MS = 5000;

    private static final int CONV = 0x5A5A;

    private KcpDatagramPackingReport() {
    }

    public static void main(String[] args) throws Throwable {
        int pingpongCount = intArg(args, "--pingpong=", 200);
        int burstCount = intArg(args, "--burst=", 50);
        Path out = pathArg(args, "--out=");

        List<String> report = new ArrayList<String>();
        report.add("场景\t数据报\t分段\tPUSH\tACK\t消息\t数据报/消息\t平均段/报\t段数分布(段:报)");

        // C 与 D 不需要引擎：它们是「合并能到什么程度」的上限，先跑，避免被引擎启动失败挡住。
        report.add(scenarioBareKcpManyMessagesPerFlush(10));
        report.add(scenarioBareKcpAckPacking(10));

        EngineHolder engine = startEngine();
        try {
            report.add(scenarioEngineSequential(engine, pingpongCount));
            report.add(scenarioEngineBurst(engine, burstCount));
        } finally {
            engine.stop();
        }

        String text = String.join("\n", report) + "\n";
        System.out.print(text);
        if (out != null) {
            Path parent = out.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(out, text, StandardCharsets.UTF_8);
            System.out.println("已写入 " + out.toAbsolutePath());
        }
    }

    // ------------------------------------------------------------------ 场景 A / B：真实引擎

    /** A：一次一条请求、等响应 —— 引擎的请求-响应形态。 */
    private static String scenarioEngineSequential(EngineHolder engine, int count) throws Exception {
        Peer peer = new Peer(engine.port);
        try {
            claim(engine.transportManager, peer);
            DatagramStats stats = new DatagramStats();
            for (int i = 0; i < count; i++) {
                peer.send(PING_FRAME);
                peer.receive(stats);
            }
            return stats.row("A 引擎 pingpong 串行", count);
        } finally {
            peer.close();
        }
    }

    /** B：连发 N 条、不等响应 —— 广播推送的同形负载（同一会话的多次发送排在同一条 EventLoop 上）。 */
    private static String scenarioEngineBurst(EngineHolder engine, int count) throws Exception {
        Peer peer = new Peer(engine.port);
        try {
            claim(engine.transportManager, peer);
            for (int i = 0; i < count; i++) {
                peer.send(PING_FRAME);
            }
            DatagramStats stats = new DatagramStats();
            for (int i = 0; i < count; i++) {
                peer.receive(stats);
            }
            return stats.row("B 引擎突发 " + count + " 条", count);
        } finally {
            peer.close();
        }
    }

    // ------------------------------------------------------------------ 场景 C / D：纯协议层上限

    /** C：N 条消息攒着、一次 flush —— 「按包缓冲」在协议层能做到的样子。 */
    private static String scenarioBareKcpManyMessagesPerFlush(int messages) {
        List<byte[]> wire = new ArrayList<byte[]>();
        KcpConnection sender = new KcpConnection(CONV, (data, offset, length, c) ->
                wire.add(Arrays.copyOfRange(data, offset, offset + length)));
        KcpParameters.from(null, "packing-sender").applyTo(sender);

        int now = 1_000;
        for (int i = 0; i < messages; i++) {
            sender.send(PING_FRAME, 0, PING_FRAME.length);
        }
        sender.update(now);
        sender.flush();

        DatagramStats stats = new DatagramStats();
        for (byte[] datagram : wire) {
            stats.record(datagram, datagram.length);
        }
        return stats.row("C 裸 KCP：" + messages + " 条消息一次 flush", messages);
    }

    /** D：收下 N 个数据报后只 flush 一次 —— ACK 侧的合并上限。 */
    private static String scenarioBareKcpAckPacking(int messages) {
        List<byte[]> toReceiver = new ArrayList<byte[]>();
        KcpConnection sender = new KcpConnection(CONV, (data, offset, length, c) ->
                toReceiver.add(Arrays.copyOfRange(data, offset, offset + length)));
        KcpParameters.from(null, "packing-sender").applyTo(sender);

        // 一条消息一次 flush：制造 N 个各自只带 1 个 PUSH 的数据报（这正是引擎现状）。
        int now = 1_000;
        for (int i = 0; i < messages; i++) {
            sender.send(PING_FRAME, 0, PING_FRAME.length);
            now += 10;
            sender.update(now);
            sender.flush();
        }

        List<byte[]> acks = new ArrayList<byte[]>();
        KcpConnection receiver = new KcpConnection(CONV, (data, offset, length, c) ->
                acks.add(Arrays.copyOfRange(data, offset, offset + length)));
        KcpParameters.from(null, "packing-receiver").applyTo(receiver);

        receiver.update(now);
        for (byte[] datagram : toReceiver) {
            receiver.input(datagram, 0, datagram.length);
        }
        receiver.flush();

        DatagramStats stats = new DatagramStats();
        for (byte[] datagram : acks) {
            stats.record(datagram, datagram.length);
        }
        return stats.row("D 裸 KCP：收 " + messages + " 报后 flush 一次（ACK）", messages);
    }

    // ------------------------------------------------------------------ 引擎测试样例

    private static EngineHolder startEngine() throws Throwable {
        String originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
        String originalWorkspacePath = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
        String originalProtoDescPath = System.getProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
        String originalProtoMappingPath = System.getProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);

        Path baseDir = Files.createTempDirectory("engine-kcp-packing-base");
        Path workspaceDir = Files.createTempDirectory("engine-kcp-packing-workspace");
        Path protoDir = Files.createTempDirectory("engine-kcp-packing-proto");
        CmdWireFixture.write(protoDir);
        Files.writeString(baseDir.resolve("engine.yaml"), String.join("\n",
                "host: \"127.0.0.1\"",
                "tcpServerPort: 0",
                "tcpInByteNumLimit: 4096",
                ""), StandardCharsets.UTF_8);
        // 不写 kcp 块：走默认参数（mtu=1400 / interval=10 / fastResend=2 / nc=1），
        // 与压测端 RunOwnEngineBaseline 的默认值一致 —— 结论要对得上生产默认配置。
        Files.writeString(baseDir.resolve("transport.yaml"), String.join("\n",
                "transportEngines:",
                "  - className: \"" + KcpNettyEngine.class.getName() + "\"",
                "    port: 0",
                ""), StandardCharsets.UTF_8);

        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());
        System.setProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, protoDir.toString());
        System.setProperty(SystemPropertyKeys.PROTO_MAPPING_PATH, protoDir.toString());

        EngineHolder holder = new EngineHolder();
        holder.originalProperties = new String[]{originalConfigPath, originalWorkspacePath,
                originalProtoDescPath, originalProtoMappingPath};
        holder.engine = new GameServerEngine();
        holder.engine.getConfig().execute();
        holder.engine.getMessageHandlerFactory().execute();
        holder.transportManager = holder.engine.getTransportManager();
        holder.transportManager.execute();
        holder.port = holder.transportManager.getTransportEngines().get(0).getBoundPort();
        return holder;
    }

    /** 引擎 + 它的属性现场；{@link #stop()} 负责回滚并把系统属性还原。 */
    private static final class EngineHolder {

        private GameServerEngine engine;
        private TransportManager transportManager;
        private int port;
        private String[] originalProperties;

        void stop() {
            try {
                if (transportManager != null) {
                    transportManager.rollback();
                }
                if (engine != null && engine.getMessageHandlerFactory() != null) {
                    engine.getMessageHandlerFactory().rollback();
                }
            } finally {
                String[] keys = {SystemPropertyKeys.CONFIG_PATH, SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                        SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, SystemPropertyKeys.PROTO_MAPPING_PATH};
                for (int i = 0; i < keys.length; i++) {
                    if (originalProperties[i] == null) {
                        System.clearProperty(keys[i]);
                    } else {
                        System.setProperty(keys[i], originalProperties[i]);
                    }
                }
            }
        }
    }

    /** 走真实的「登记表签票 → 认领帧 → OK」路径：未认领的会话收不到业务响应。 */
    private static void claim(TransportManager transportManager, Peer peer) throws Exception {
        KcpSessionManager manager = ((KcpNettyEngine) transportManager.getTransportEngines().get(0))
                .getSessionManager();
        // 先发一帧让服务端建出会话（认领凭证是签给「已存在的会话」的）。
        peer.send(PING_FRAME);
        KcpSessionImpl session = awaitSession(manager, peer.address(), WAIT_MS);
        UdpClaimRegistry registry = transportManager.getUdpClaimRegistry();
        byte[] ticket = registry.issue(session);
        peer.send(claimFrame(ticket));
        DatagramStats ignored = new DatagramStats();
        byte[] ack = peer.receive(ignored);
        if (ack.length != UdpClaimProtocol.ACK_FRAME_BYTES || (ack[4] & 0xFF) != MessageTypes.UDP_CLAIM_ACK) {
            throw new IllegalStateException("认领应答形状不对：长度=" + ack.length
                    + "，类型=" + (ack.length > 4 ? (ack[4] & 0xFF) : -1));
        }
    }

    private static KcpSessionImpl awaitSession(KcpSessionManager manager, InetSocketAddress peer, int timeoutMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (true) {
            KcpSessionImpl session = manager.sessionFor(peer, CONV);
            if (session != null) {
                return session;
            }
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("5 秒内没能为 " + peer + " conv=" + CONV + " 建出会话");
            }
            Thread.sleep(5);
        }
    }

    private static byte[] claimFrame(byte[] token) {
        byte[] frame = new byte[UdpClaimRegistry.CLAIM_FRAME_BYTES];
        int bodyLength = UdpClaimRegistry.CLAIM_FRAME_BYTES - 4;
        frame[0] = (byte) (bodyLength >>> 24);
        frame[1] = (byte) (bodyLength >>> 16);
        frame[2] = (byte) (bodyLength >>> 8);
        frame[3] = (byte) bodyLength;
        frame[4] = MessageTypes.UDP_CLAIM;
        frame[5] = UdpClaimProtocol.VERSION;
        System.arraycopy(token, 0, frame, 6, token.length);
        return frame;
    }

    // ------------------------------------------------------------------ 客户端

    /** 一个 UDP 端口 + 一条 KCP 连接；收到的每个数据报都先数分段，再传给 KCP。 */
    private static final class Peer implements AutoCloseable {

        private final DatagramSocket socket;
        private final KcpConnection connection;
        private final List<byte[]> outbox = new ArrayList<byte[]>();
        private final InetSocketAddress target;

        Peer(int port) throws IOException {
            socket = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
            socket.setSoTimeout(WAIT_MS);
            target = new InetSocketAddress("127.0.0.1", port);
            connection = new KcpConnection(CONV, (data, offset, length, c) ->
                    outbox.add(Arrays.copyOfRange(data, offset, offset + length)));
            KcpParameters.from(null, "packing-peer").applyTo(connection);
        }

        InetSocketAddress address() {
            return new InetSocketAddress(socket.getLocalAddress(), socket.getLocalPort());
        }

        void send(byte[] frame) throws IOException {
            int sent = connection.send(frame, 0, frame.length);
            if (sent != frame.length) {
                throw new IOException("KCP send 只接收了 " + sent + "/" + frame.length + " 字节");
            }
            connection.update(KcpClock.nowMs());
            connection.flush();
            flushOutbox();
        }

        byte[] receive(DatagramStats stats) throws IOException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS);
            while (true) {
                byte[] message = pollMessage();
                if (message != null) {
                    return message;
                }
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remainingMs <= 0) {
                    throw new SocketTimeoutException("等待响应超时（" + WAIT_MS + "ms）");
                }
                socket.setSoTimeout((int) remainingMs);
                receiveOneDatagram(stats);
            }
        }

        private byte[] pollMessage() {
            int peek = connection.peekSize();
            if (peek < 0) {
                return null;
            }
            byte[] message = new byte[peek];
            int length = connection.receive(message, 0, peek);
            return length < 0 ? null : Arrays.copyOf(message, length);
        }

        private void receiveOneDatagram(DatagramStats stats) throws IOException {
            DatagramPacket packet = new DatagramPacket(new byte[2048], 2048);
            socket.receive(packet);
            stats.record(packet.getData(), packet.getLength());
            connection.update(KcpClock.nowMs());
            int result = connection.input(packet.getData(), 0, packet.getLength());
            if (result != 0) {
                throw new IOException("KCP 拒绝了一个数据报（结果码 " + result + "）");
            }
            connection.flush();
            flushOutbox();
        }

        private void flushOutbox() throws IOException {
            for (byte[] datagram : outbox) {
                socket.send(new DatagramPacket(datagram, datagram.length, target));
            }
            outbox.clear();
        }

        @Override
        public void close() {
            socket.close();
        }
    }

    // ------------------------------------------------------------------ 计数与解析

    /** 数据报与分段的计数（含「每个数据报几段」的分布）。 */
    private static final class DatagramStats {

        private int datagrams;
        private int segments;
        private int push;
        private int ack;
        private final Map<Integer, Integer> histogram = new TreeMap<Integer, Integer>();

        void record(byte[] datagram, int length) {
            int count = countSegments(datagram, length);
            if (count < 0) {
                throw new IllegalStateException("数据报形状非法（长度 " + length + "）："
                        + "分段头按 24 字节解析后对不上");
            }
            datagrams++;
            segments += count;
            histogram.merge(count, 1, Integer::sum);
            int pos = 0;
            while (length - pos >= SEGMENT_HEADER_BYTES) {
                int command = datagram[pos + 4] & 0xFF;
                if (command == CMD_PUSH) {
                    push++;
                } else if (command == CMD_ACK) {
                    ack++;
                }
                int payload = readIntLittleEndian(datagram, pos + 20);
                pos += SEGMENT_HEADER_BYTES + payload;
            }
        }

        String row(String scenario, int messages) {
            StringBuilder histogramText = new StringBuilder();
            for (Map.Entry<Integer, Integer> entry : histogram.entrySet()) {
                if (histogramText.length() > 0) {
                    histogramText.append(',');
                }
                histogramText.append(entry.getKey()).append(':').append(entry.getValue());
            }
            return scenario + "\t" + datagrams + "\t" + segments + "\t" + push + "\t" + ack + "\t"
                    + messages + "\t" + ratio(datagrams, messages) + "\t" + ratio(segments, datagrams)
                    + "\t" + histogramText;
        }

        private static String ratio(int numerator, int denominator) {
            return denominator == 0 ? "-" : String.format(java.util.Locale.ROOT, "%.2f",
                    (double) numerator / denominator);
        }
    }

    /** 数一个数据报里的分段数；{@code -1} = 形状非法。 */
    private static int countSegments(byte[] datagram, int length) {
        int pos = 0;
        int count = 0;
        while (length - pos >= SEGMENT_HEADER_BYTES) {
            int payload = readIntLittleEndian(datagram, pos + 20);
            if (payload < 0 || length - pos - SEGMENT_HEADER_BYTES < payload) {
                return -1;
            }
            pos += SEGMENT_HEADER_BYTES + payload;
            count++;
        }
        return pos == length ? count : -1;
    }

    private static int readIntLittleEndian(byte[] buffer, int pos) {
        return (buffer[pos] & 0xFF)
                | ((buffer[pos + 1] & 0xFF) << 8)
                | ((buffer[pos + 2] & 0xFF) << 16)
                | ((buffer[pos + 3] & 0xFF) << 24);
    }

    // ------------------------------------------------------------------ 参数

    private static int intArg(String[] args, String prefix, int defaultValue) {
        String raw = stringArg(args, prefix);
        return raw == null ? defaultValue : Integer.parseInt(raw);
    }

    private static Path pathArg(String[] args, String prefix) {
        String raw = stringArg(args, prefix);
        return raw == null ? null : Path.of(raw);
    }

    private static String stringArg(String[] args, String prefix) {
        for (String arg : args) {
            if (arg.startsWith(prefix)) {
                return arg.substring(prefix.length());
            }
        }
        return null;
    }
}
