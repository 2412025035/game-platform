package com.zyd.game.engine.transport.tls;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Random;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.handler.EMessageHandler;
import com.zyd.game.engine.message.cmd.CmdWireFixture;
import com.zyd.game.engine.transport.AbstractTransportEngine;
import com.zyd.game.engine.transport.TransportManager;
import com.zyd.game.engine.transport.tcp.TCPNettyEngine;
import com.zyd.game.engine.transport.websocket.WebSocketNettyEngine;

/**
 * <b>端到端</b>：TLS 端点真的能用 —— 用 JSSE 的 {@code SSLSocket}（独立于 Netty 的实现）
 * 连上去做完整的请求-响应往返，并守住三条负例。
 *
 * <h2>为什么必须有这一条</h2>
 * {@link TlsContextFactoryTest} 只证明"配置能被校验、上下文能建出来"，<b>不绑端口、不发连接</b>。
 * 而"配了 TLS 实际跑明文"这种错误恰好只在<b>真实连接</b>上才暴露 —— 所以这里必须真的握手。
 * 客户端刻意用 JSSE 而不是 Netty：Netty-to-Netty 时两边可能共享同一处错误理解
 * （协议版本、ALPN、证书格式），"自己和自己握手成功"什么都证明不了；
 * {@code SSLSocket} 是标准实现，也就更接近浏览器。
 *
 * <h2>覆盖范围</h2>
 * <ul>
 * <li>同一个 JVM 里<b>三个端点同时服务</b>：明文 TCP、TLS TCP、{@code wss} —— 加密是
 * <b>逐端点</b>的，不是全局开关；</li>
 * <li>明文 TCP 端点仍然照旧工作（回归：不写 {@code tls} 块 = 明文，管线与改造前一致）；</li>
 * <li>TLS TCP 与 {@code wss} 上各完成一次心跳往返；</li>
 * <li><b>负例 ①</b>：客户端不信任该证书 → 握手失败（证明 TLS 真的在起作用）；</li>
 * <li><b>负例 ②</b>：明文客户端连 TLS 端点 → 拿不到 WebSocket 升级（证明开关有效）；</li>
 * <li><b>负例 ③</b>：{@code clientAuth=require} 而客户端不出示证书 → 连不上（mTLS 真的在起作用）；</li>
 * <li><b>正例 ④</b>：{@code clientAuth=require} + 出示受信任的客户端证书 → 往返成功。</li>
 * </ul>
 *
 * <h2>不覆盖</h2>
 * 整条引擎命令链（{@code engine.start()}）。这里只跑"配置 → 处理器表 → 传输引擎"三段
 * （与 {@code MultiTransportServeTest} 同样的做法）：{@code engine.start()} 会绑端口、
 * 写状态文件，还会关掉进程级 actor runtime 从而污染同 JVM 的其它用例。
 * 心跳处理器是<b>同步</b>的（不经泳道），所以本用例不依赖 actor runtime。
 *
 * <h2>敏感性验证（1:1，实测）</h2>
 * 把 {@code TlsPipeline.addIfEnabled} 改成直接 {@code return}（即永远不插 SslHandler）→
 * TLS TCP 与 {@code wss} 的往返全部超时失败，而明文那条仍然通过 —— 这正是"开关没接上"的形态；
 * 把 {@code AbstractTransportEngine} 的 {@code getSslContext()} 传成 {@code null} 给
 * initializer → 同上；把 {@code TlsContextFactory.resolveClientAuth} 的 {@code require}
 * 当成 {@code NONE} → {@link #mtlsWithoutClientCertificateIsRejected} 失败（本该连不上却拿到了回包）。
 *
 * <h2>并发约定</h2>
 * JUnit 默认单线程。两个引擎在 {@link #startServers()} 里起、在 {@link #stopServers()} 里
 * <b>逆序</b>回滚；端点端口全部写 {@code 0}（OS 分配），所以不与其它用例抢端口。
 * 系统属性在本类里设置并在 {@link #stopServers()} 还原。
 */
public class TlsTransportRoundTripTest {

    private static final byte PING_PONG = EMessageHandler.PING_PONG.type;

    /** 单次网络等待上限：真实往返，给足余量但不至于挂死。 */
    private static final int WAIT_MS = 5000;

    private static GameServerEngine plainAndTlsEngine;
    private static GameServerEngine mtlsEngine;
    private static int plainTcpPort;
    private static int tlsTcpPort;
    private static int wssPort;
    private static int mtlsWssPort;

    private static String originalConfigPath;
    private static String originalWorkspacePath;
    private static String originalProtoDescPath;
    private static String originalProtoMappingPath;

    @BeforeClass
    public static void startServers() throws Throwable {
        originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
        originalWorkspacePath = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
        originalProtoDescPath = System.getProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
        originalProtoMappingPath = System.getProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);

        String cert = TlsTestFixture.serverCert().toString();
        String key = TlsTestFixture.serverKey().toString();

        // 引擎 A：三个端点同时服务 —— 明文 TCP / TLS TCP / wss（客户端证书默认不要求）。
        plainAndTlsEngine = startEngine(String.join("\n",
                "transportEngines:",
                "  - className: \"" + TCPNettyEngine.class.getName() + "\"",
                "    port: 0",
                "  - className: \"" + TCPNettyEngine.class.getName() + "\"",
                "    port: 0",
                "    tls:",
                "      certFile: \"" + yamlPath(cert) + "\"",
                "      keyFile: \"" + yamlPath(key) + "\"",
                "  - className: \"" + WebSocketNettyEngine.class.getName() + "\"",
                "    port: 0",
                "    tls:",
                "      certFile: \"" + yamlPath(cert) + "\"",
                "      keyFile: \"" + yamlPath(key) + "\"",
                ""));
        plainTcpPort = boundPort(plainAndTlsEngine, 0);
        tlsTcpPort = boundPort(plainAndTlsEngine, 1);
        wssPort = boundPort(plainAndTlsEngine, 2);

        // 引擎 B：wss + clientAuth=require，信任测试样例里的客户端自签证书（它自己就是信任锚）。
        mtlsEngine = startEngine(String.join("\n",
                "transportEngines:",
                "  - className: \"" + WebSocketNettyEngine.class.getName() + "\"",
                "    port: 0",
                "    tls:",
                "      certFile: \"" + yamlPath(cert) + "\"",
                "      keyFile: \"" + yamlPath(key) + "\"",
                "      clientAuth: require",
                "      trustCertFile: \"" + yamlPath(TlsTestFixture.clientCert().toString()) + "\"",
                ""));
        mtlsWssPort = boundPort(mtlsEngine, 0);
    }

    @AfterClass
    public static void stopServers() {
        rollback(mtlsEngine);
        rollback(plainAndTlsEngine);
        mtlsEngine = null;
        plainAndTlsEngine = null;
        restore(SystemPropertyKeys.CONFIG_PATH, originalConfigPath);
        restore(SystemPropertyKeys.WORKSPACE_CONFIG_PATH, originalWorkspacePath);
        restore(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, originalProtoDescPath);
        restore(SystemPropertyKeys.PROTO_MAPPING_PATH, originalProtoMappingPath);
    }

    /**
     * 不写 {@code tls} 块的端点仍是<b>明文</b>（加密默认关闭的回归守卫）：
     * 明文 socket 直连就能完成心跳往返。
     */
    @Test
    public void plaintextEndpointWithoutTlsBlockStillWorks() throws IOException {
        assertEquals("没写 tls 块的端点必须照旧跑明文（默认关闭加密）",
                PING_PONG, plainTcpPingPong(plainTcpPort));
    }

    /** TLS TCP 端点：JSSE 握手 + 帧往返（同一进程里与明文端点同时在线）。 */
    @Test
    public void tlsTcpEndpointServesPingPongOverTls() throws IOException {
        SSLContext context = TlsTestFixture.jsseClientContext(true, null);
        assertEquals("TLS TCP 端点必须能完成一次加密往返", PING_PONG, tlsTcpPingPong(context, tlsTcpPort));
    }

    /** {@code wss} 端点：TLS + WebSocket 升级 + 掩码二进制帧往返。 */
    @Test
    public void wssEndpointServesPingPongOverTls() throws IOException {
        SSLContext context = TlsTestFixture.jsseClientContext(true, null);
        assertEquals("wss 端点必须能完成一次加密的 WebSocket 往返", PING_PONG, wssPingPong(context, wssPort));
    }

    /**
     * <b>负例 ①</b>：客户端不信任该证书 → 握手必须失败。
     * <p>
     * 这是"TLS 真的在起作用"的判据：如果服务端其实在跑明文（配了 TLS 却没用上），
     * 这个客户端会<b>成功</b>完成 WebSocket 升级 —— 本用例会失败。
     */
    @Test
    public void clientThatDoesNotTrustTheCertificateFailsHandshake() throws IOException {
        SSLContext context = TlsTestFixture.jsseClientContext(false, null);
        try {
            int type = wssPingPong(context, wssPort);
            fail("客户端不信任该自签证书时握手必须失败，实际拿到了响应 type=" + type);
        } catch (SSLException expected) {
            // 期望路径：PKIX 路径构建失败（证书不在信任库里）
        }
    }

    /**
     * <b>负例 ②</b>：明文客户端连 TLS 端点 → 拿不到 WebSocket 升级。
     * <p>
     * 判据是"连接被关掉"而不是"回一个错误页面"：{@code SslHandler} 看到的第一批字节不是
     * TLS 记录（{@code GET ...} 的首字节是 {@code G}），握手直接失败、连接关闭。
     */
    @Test
    public void plaintextClientCannotUpgradeOnTlsEndpoint() throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress("127.0.0.1", wssPort), WAIT_MS);
        socket.setSoTimeout(WAIT_MS);
        try {
            webSocketHandshake(socket.getInputStream(), socket.getOutputStream(), wssPort);
            fail("明文客户端不应该能在 TLS 端点上完成 WebSocket 升级（说明该端点其实没在加密）");
        } catch (IOException expected) {
            // 期望路径：对端握手失败并关闭连接（EOF / reset）
        } finally {
            socket.close();
        }
    }

    /**
     * <b>负例 ③</b>：{@code clientAuth=require} 而客户端不出示证书 → 连不上。
     * <p>
     * <b>为什么不能断言"startHandshake 抛异常"</b>：TLS 1.3 的客户端证书是在握手
     * <b>之后</b>才校验的（服务端先把自己的 Finished 发出去），所以失败会出现在
     * 握手后的第一次读写上。判据取"最终拿不到有效往返"，两种协议版本下都成立。
     */
    @Test
    public void mtlsWithoutClientCertificateIsRejected() throws IOException {
        SSLContext context = TlsTestFixture.jsseClientContext(true, null);
        try {
            int type = wssPingPong(context, mtlsWssPort);
            fail("clientAuth=require 且不出示客户端证书时必须连不上，实际拿到了响应 type=" + type);
        } catch (IOException expected) {
            // 期望路径：TLS 1.2 在 startHandshake 抛、TLS 1.3 在握手后的第一次读写抛
        }
    }

    /** <b>正例 ④</b>：{@code clientAuth=require} + 出示受信任的客户端证书 → 正常往返。 */
    @Test
    public void mtlsAcceptsTrustedClientCertificate() throws IOException {
        SSLContext context = TlsTestFixture.jsseClientContext(true, TlsTestFixture.clientKeyStore());
        assertEquals("出示受信任的客户端证书时必须能正常往返",
                PING_PONG, wssPingPong(context, mtlsWssPort));
    }

    // ------------------------------------------------------------------
    // 起引擎 / 读端口
    // ------------------------------------------------------------------

    /**
     * 用给定的 {@code transport.yaml} 起一个"只跑配置 + 处理器表 + 传输层"的引擎。
     * <p>
     * 不调用 {@code engine.start()}：那会绑端口、写状态文件，还会关掉进程级 actor runtime
     * （关掉之后同 JVM 的其它用例全挂）。
     */
    private static GameServerEngine startEngine(String transportYaml) throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-tls-base");
        Path workspaceDir = Files.createTempDirectory("engine-tls-workspace");
        Path protoDir = Files.createTempDirectory("engine-tls-proto");
        // 处理器表执行时会连带启动两个 CmdPb 处理器，它们要读 proto 资源路径
        // （路径只来自系统属性，没配就是启动期失败）。本用例只用心跳，但前置条件仍要真的满足。
        CmdWireFixture.write(protoDir);
        Files.writeString(baseDir.resolve("transport.yaml"), transportYaml, StandardCharsets.UTF_8);
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());
        System.setProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, protoDir.toString());
        System.setProperty(SystemPropertyKeys.PROTO_MAPPING_PATH, protoDir.toString());

        GameServerEngine engine = new GameServerEngine();
        engine.getConfig().execute();
        engine.getMessageHandlerFactory().execute();
        engine.getTransportManager().execute();
        return engine;
    }

    private static int boundPort(GameServerEngine engine, int index) {
        TransportManager transportManager = engine.getTransportManager();
        AbstractTransportEngine endpoint = transportManager.getTransportEngines().get(index);
        int port = endpoint.getBoundPort();
        assertTrue("端点 " + index + " 必须绑到 OS 分配的端口，实际=" + port, port > 0);
        return port;
    }

    private static void rollback(GameServerEngine engine) {
        if (engine == null) {
            return;
        }
        try {
            engine.getTransportManager().rollback();
            engine.getMessageHandlerFactory().rollback();
        } catch (Throwable t) {
            // 收尾失败不应该掩盖用例本身的失败结论，但要留下痕迹。
            t.printStackTrace();
        }
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    /** YAML 里用双引号包路径，Windows 的反斜杠会被当成转义符 —— 统一成正斜杠。 */
    private static String yamlPath(String path) {
        return path.replace('\\', '/');
    }

    // ------------------------------------------------------------------
    // 客户端：TCP 帧格式就是引擎的约定 [4字节长度][1字节类型][body]
    // ------------------------------------------------------------------

    private static int plainTcpPingPong(int port) throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress("127.0.0.1", port), WAIT_MS);
        socket.setSoTimeout(WAIT_MS);
        try {
            return tcpPingPong(socket.getInputStream(), socket.getOutputStream());
        } finally {
            socket.close();
        }
    }

    private static int tlsTcpPingPong(SSLContext context, int port) throws IOException {
        SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket("127.0.0.1", port);
        socket.setSoTimeout(WAIT_MS);
        try {
            socket.startHandshake();
            return tcpPingPong(socket.getInputStream(), socket.getOutputStream());
        } finally {
            socket.close();
        }
    }

    private static int tcpPingPong(InputStream in, OutputStream out) throws IOException {
        // 长度 1 = 只有类型字节（心跳体可以为空，处理器照样回包）
        out.write(new byte[]{0, 0, 0, 1, PING_PONG});
        out.flush();
        int length = readInt(in);
        assertTrue("响应长度不合理：" + length, length >= 1 && length <= 4096);
        byte[] body = new byte[length];
        readFully(in, body);
        return body[0] & 0xFF;
    }

    // ------------------------------------------------------------------
    // 客户端：WebSocket（真实握手 + 掩码二进制帧，RFC 6455）
    // ------------------------------------------------------------------

    private static int wssPingPong(SSLContext context, int port) throws IOException {
        SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket("127.0.0.1", port);
        socket.setSoTimeout(WAIT_MS);
        try {
            socket.startHandshake();
            webSocketHandshake(socket.getInputStream(), socket.getOutputStream(), port);
            writeMaskedBinaryFrame(socket.getOutputStream(), new byte[]{0, 0, 0, 1, PING_PONG});
            byte[] payload = readServerFrame(socket.getInputStream());
            assertTrue("WS 响应帧至少要装下 4 字节长度前缀 + 1 字节类型，实际 " + payload.length,
                    payload.length >= 5);
            assertEquals("WS 帧里的长度前缀必须与内容一致", payload.length - 4, readInt(payload, 0));
            return payload[4] & 0xFF;
        } finally {
            socket.close();
        }
    }

    private static void webSocketHandshake(InputStream in, OutputStream out, int port) throws IOException {
        byte[] keyBytes = new byte[16];
        new Random(42).nextBytes(keyBytes);
        String request = "GET /ws HTTP/1.1\r\n"
                + "Host: 127.0.0.1:" + port + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + Base64.getEncoder().encodeToString(keyBytes) + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "\r\n";
        out.write(request.getBytes(StandardCharsets.US_ASCII));
        out.flush();

        String statusLine = readHttpLine(in);
        assertTrue("WebSocket 握手失败，状态行：" + statusLine, statusLine.contains("101"));
        String line;
        while (!(line = readHttpLine(in)).isEmpty()) {
            // 响应头字段，忽略；循环停在空行上
        }
    }

    /**
     * 逐字节读一行（到 {@code \n} 为止）。
     * <p>
     * 必须逐字节读、读到空行就停：多读一个字节就会把紧随其后的帧吃掉，
     * 而那正是握手之后客户端马上要发的东西。
     * <p>
     * <b>EOF 抛 {@link IOException} 而不是返回空串</b>：负例用例靠"连接被关掉"来判定拒绝，
     * 若 EOF 被当成正常空行，负例就会以断言失败（而不是预期的 IO 异常）收场。
     */
    private static String readHttpLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                byte[] bytes = line.toByteArray();
                int end = bytes.length > 0 && bytes[bytes.length - 1] == '\r' ? bytes.length - 1 : bytes.length;
                return new String(bytes, 0, end, StandardCharsets.US_ASCII);
            }
            line.write(b);
        }
        throw new IOException("对端在 HTTP 状态行读完之前关闭了连接（EOF）");
    }

    private static void writeMaskedBinaryFrame(OutputStream out, byte[] payload) throws IOException {
        byte[] mask = new byte[4];
        new Random(7).nextBytes(mask);
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(0x82);                       // FIN + binary
        frame.write(0x80 | payload.length);      // MASK + 长度（< 126）
        frame.write(mask);
        for (int i = 0; i < payload.length; i++) {
            frame.write(payload[i] ^ mask[i % 4]);
        }
        out.write(frame.toByteArray());
        out.flush();
    }

    private static byte[] readServerFrame(InputStream in) throws IOException {
        int first = in.read();
        int second = in.read();
        if (first == -1 || second == -1) {
            throw new IOException("读 WebSocket 响应帧时连接已关闭（EOF）");
        }
        int length = second & 0x7F;
        if (length == 126) {
            length = (in.read() << 8) | in.read();
        } else if (length == 127) {
            long longLength = 0;
            for (int i = 0; i < 8; i++) {
                longLength = (longLength << 8) | in.read();
            }
            length = (int) longLength;
        }
        byte[] payload = new byte[length];
        readFully(in, payload);
        return payload;
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private static int readInt(InputStream in) throws IOException {
        byte[] bytes = new byte[4];
        readFully(in, bytes);
        return readInt(bytes, 0);
    }

    private static int readInt(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xFF) << 24) | ((bytes[offset + 1] & 0xFF) << 16)
                | ((bytes[offset + 2] & 0xFF) << 8) | (bytes[offset + 3] & 0xFF);
    }

    private static void readFully(InputStream in, byte[] target) throws IOException {
        int read = 0;
        while (read < target.length) {
            int count = in.read(target, read, target.length - read);
            if (count == -1) {
                throw new IOException("读满 " + target.length + " 字节之前连接已关闭（已读 " + read + "）");
            }
            read += count;
        }
    }
}
