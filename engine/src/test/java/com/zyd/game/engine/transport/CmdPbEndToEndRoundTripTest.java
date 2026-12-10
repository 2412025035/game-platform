package com.zyd.game.engine.transport;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.handler.EMessageHandler;
import com.zyd.game.engine.message.cmd.CmdWireFixture;
import com.zyd.game.engine.transport.tcp.TCPNettyEngine;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.Deflater;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * <b>端到端</b>：一条真实的 CmdPb 请求走完整条链路并拿到响应。
 *
 * <p>
 * <b>为什么必须有这一条</b>：引擎测试树里此前<b>没有</b>任何用例证明"CmdPb 请求真的能被处理"——
 * {@code message/xt/CmdPbWireFormatTest} 只到<b>字节级编解码</b>（造一个 {@code MyByteBuffer}
 * 交给 {@code MessageCreator}），{@code transport/MultiTransportServeTest} 只走<b>心跳</b>
 * （同步处理器，不经泳道）。而这条链路上每一跳都可能单独出错：帧切分、类型分派、
 * proto 池加载、cmd 分发、泳道串行化、响应组帧与写出 —— 只有真的发一条、真的收回来才能一起覆盖。
 * 它也是"proto 资源路径配齐后引擎真能用"的正面证据（反面由
 * {@code handler/CmdPbProtoPathRequiredTest} 守着）。
 *
 * <p>
 * <b>覆盖范围（不要高估）</b>：
 * <ul>
 * <li><b>覆盖</b>：TCP 上发一条<b>无序号 Protobuf</b> 扩展消息（{@code type=2}），
 * 经泳道（{@code SessionRequestLane} → 会话 actor）分发到
 * {@link CmdPbEndToEndExtension}，收到<b>逐字节固定</b>的响应帧；
 * 同一连接上连发两条不同 {@code value}，证明响应确实是<b>针对这一条请求</b>生成的。</li>
 * <li><b>不覆盖</b>：整条引擎命令链（{@code engine.start()}）、带序号（{@code type=4}）与
 * JSON 载荷的组合（那 4 种组合由 {@code CmdPbWireFormatTest} 逐字节守着）、
 * 真实业务 schema（测试样例是自建的，见 {@link CmdWireFixture}）。</li>
 * </ul>
 *
 * <p>
 * <b>敏感性验证（1:1，实测）</b>：
 * 把 {@code CmdPbWithoutSeqMessageHandler} 的 {@code reloadResource()} 改成不装映射池
 * （或把 proto 路径指向空目录）→ 本用例在读取响应时超时失败（服务端查不到 cmd 对应的消息类）；
 * 把 {@code ExtensionManager.addListeners} 的注册去掉 → 同样超时（分发器找不到监听器）；
 * 把响应值改回原样回显（不 +1）→ 第二条断言（{@code 0x2A}）失败。
 *
 * <p>
 * <b>进程级 actor runtime</b>：本用例会触发 {@code SessionRequestLane} 的静态初始化
 * （首次提交时自动登记，见其类注释），因此<b>刻意不关闭</b>它 ——
 * 关掉之后同一 JVM 里后续用例全部失效（与 {@code SessionRequestLaneTest} 同一条约定）。
 *
 * <p>
 * <b>并发约定</b>：JUnit 默认单线程；端口用 {@code 0}（OS 分配），不与其它用例抢端口。
 */
public class CmdPbEndToEndRoundTripTest {

    /** 单次网络等待上限：真实往返，给足余量但不至于挂死。 */
    private static final int WAIT_MS = 5000;

    /** 第一次请求的 {@code value}（{@code 7} → 期望响应 {@code 8}）。 */
    private static final int FIRST_VALUE = 7;

    /** 第二次请求的 {@code value}（{@code 41} → 期望响应 {@code 42}）。 */
    private static final int SECOND_VALUE = 41;

    private String originalConfigPath;
    private String originalWorkspacePath;
    private String originalProtoDescPath;
    private String originalProtoMappingPath;

    @Before
    public void saveProperties() {
        originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
        originalWorkspacePath = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
        originalProtoDescPath = System.getProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
        originalProtoMappingPath = System.getProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);
    }

    @After
    public void restore() {
        restore(SystemPropertyKeys.CONFIG_PATH, originalConfigPath);
        restore(SystemPropertyKeys.WORKSPACE_CONFIG_PATH, originalWorkspacePath);
        restore(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, originalProtoDescPath);
        restore(SystemPropertyKeys.PROTO_MAPPING_PATH, originalProtoMappingPath);
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    @Test
    public void realCmdpbRequestGoesThroughTheLaneAndComesBack() throws Throwable {
        GameServerEngine engine = startEngine();
        // 必须用【引擎自己持有的】那个 TransportManager：扩展回包走的就是它
        // （自己 new 一个的话回包会打到空列表上被丢弃，现象与"没回包"一样，见 TransportManager 的注释）。
        TransportManager transportManager = engine.getTransportManager();
        try {
            int port = transportManager.getTransportEngines().get(0).getBoundPort();
            assertTrue("TCP 引擎必须绑到 OS 分配的端口，实际=" + port, port > 0);

            Socket socket = new Socket();
            socket.connect(new InetSocketAddress("127.0.0.1", port), WAIT_MS);
            socket.setSoTimeout(WAIT_MS);
            try {
                assertArrayEquals("CmdPb 响应帧与约定不符（帧布局 / cmd 回显 / 载荷）："
                        + "服务端要么没回、要么回成了别的东西",
                        responseFrame(FIRST_VALUE + 1), roundTrip(socket, requestFrame(FIRST_VALUE)));
                // 同一条连接上再来一条不同值的请求：证明响应是针对这一条请求生成的，
                // 而不是"第一条响应的副本"或常量
                assertArrayEquals("第二条请求的响应不对（把上一条的响应当成本条的，或者没做 +1）",
                        responseFrame(SECOND_VALUE + 1), roundTrip(socket, requestFrame(SECOND_VALUE)));
            } finally {
                socket.close();
            }
        } finally {
            transportManager.rollback();
            engine.getMessageHandlerFactory().rollback();
            engine.getExtensionManager().rollback();
        }
    }

    /**
     * 压缩请求的端到端判据（帧压缩 S1，2026-12-09）。
     *
     * <p>
     * <b>它证明什么</b>：把一个正常的 CmdPb 请求体（{@code [cmd长][cmd][载荷]}）压成 103 压缩外层之后，
     * 服务端<b>解包 → 按内层类型派发</b>，业务侧拿到的是完全一样的请求 —— 所以响应与不压缩时逐字节相同。
     * 服务端此时<b>不回压缩帧</b>（S1 只做入站解压），客户端按原路径解析明文响应。
     *
     * <p>
     * <b>为什么必须走真 socket</b>：解包发生在 {@code AbstractInboundHandler.processOneMessage}，
     * 它只在真实分帧路径上跑；直接调 {@code CompressedEnvelope} 只能证明"能解开"，
     * 证明不了"解开的帧被当成内层类型派发"（例如忘了把读指针移到内层，或释放顺序错导致 double free）。
     *
     * <p>
     * <b>1:1 敏感性验证</b>：把 {@code processOneMessage} 里的
     * {@code if (msgType == COMPRESSED_ENVELOPE)} 整段删掉 → 本用例失败
     * （类型 103 在处理器表里没有对应处理器，抛 {@code IllegalRequestTypeException}，连接被关，读到 EOF）。
     */
    @Test
    public void compressedRequestIsUnwrappedAndAnswered() throws Throwable {
        GameServerEngine engine = startEngine();
        TransportManager transportManager = engine.getTransportManager();
        try {
            int port = transportManager.getTransportEngines().get(0).getBoundPort();
            assertTrue("TCP 引擎必须绑到 OS 分配的端口，实际=" + port, port > 0);

            Socket socket = new Socket();
            socket.connect(new InetSocketAddress("127.0.0.1", port), WAIT_MS);
            socket.setSoTimeout(WAIT_MS);
            try {
                // 1) 压缩请求：内层类型 = 无序号 CmdPb，内层体 = [cmd长][cmd][payload]
                assertArrayEquals("压缩请求必须被解包并按内层类型派发（不是被当成未知类型丢掉）",
                        responseFrame(FIRST_VALUE + 1),
                        roundTrip(socket, compressedFrame(EMessageHandler.CMD_PB_WITHOUT_SEQ.type,
                                innerBody(varintField(FIRST_VALUE)))));
                // 2) 同一条连接上再发一条明文请求：证明解包没有把这条连接的分帧状态搞乱
                //    （例如余留了原始帧的字节，或把已释放的缓冲继续当输入）
                assertArrayEquals("压缩帧之后，同连接的明文帧必须照常工作",
                        responseFrame(SECOND_VALUE + 1), roundTrip(socket, requestFrame(SECOND_VALUE)));
            } finally {
                socket.close();
            }
        } finally {
            transportManager.rollback();
            engine.getMessageHandlerFactory().rollback();
            engine.getExtensionManager().rollback();
        }
    }

    /**
     * S3：<b>响应跟随请求</b>（2026-12-09）。
     *
     * <p>
     * 端点开启 {@code compression.enabled: true} 之后：
     * <ul>
     *   <li>只发明文请求的连接 → 收到的仍是<b>明文</b>响应（与改造前逐字节一致）；</li>
     *   <li>发过压缩请求的连接 → 收到的<b>必须是压缩帧</b>（103），且解开后是正确响应。</li>
     * </ul>
     *
     * <p>
     * <b>为什么第二条能证明"响应真的被压了"</b>：响应体只有几字节，远小于
     * {@code minBodyBytes}（测试里配成 1 让这条路径可测），但<b>只要压了就必须带 103 类型字节</b>；
     * 没压的话第一个字节的类型就是 2。所以类型字节本身就是判据。
     *
     * <p>
     * <b>1:1 敏感性验证</b>：把 {@code AbstractTransportEngine#tryCompress} 里的
     * {@code peerSupportsCompression()} 判断删掉（改成无条件压）→ 本用例第一条断言（明文连接）失败；
     * 把 {@code sendResponse} 里的压缩分支整段删掉 → 第二条断言（压缩连接收到 103）失败。
     */
    @Test
    public void compressedSessionGetsCompressedResponseAndPlainSessionDoesNot() throws Throwable {
        GameServerEngine engine = startEngine(true);
        TransportManager transportManager = engine.getTransportManager();
        try {
            int port = transportManager.getTransportEngines().get(0).getBoundPort();
            assertTrue("TCP 引擎必须绑到 OS 分配的端口，实际=" + port, port > 0);

            // 连接 A：只发明文 → 响应必须是明文（"响应跟随请求"的保守侧）。
            // 用探针值让响应体 ≈512 字节，这样"该压却没压"与"不该压却压了"都能被观察到。
            Socket plainSocket = new Socket();
            plainSocket.connect(new InetSocketAddress("127.0.0.1", port), WAIT_MS);
            plainSocket.setSoTimeout(WAIT_MS);
            byte[] expectedPlain;
            try {
                expectedPlain = roundTrip(plainSocket, probeRequestFrame());
                assertEquals("从没发过压缩帧的连接必须收到明文响应（否则只认明文的客户端会崩）",
                        (int) EMessageHandler.CMD_PB_WITHOUT_SEQ.type, (int) expectedPlain[4]);
                // 响应体必须真的是"大响应"，否则这条用例观察不到压缩（会退化成"两边都发明文"）
                assertTrue("探针响应体应 > 500 字节，实际=" + expectedPlain.length,
                        expectedPlain.length > 500);
            } finally {
                plainSocket.close();
            }

            // 连接 B：先发压缩请求 → 这条连接之后的响应必须是压缩帧
            Socket compressedSocket = new Socket();
            compressedSocket.connect(new InetSocketAddress("127.0.0.1", port), WAIT_MS);
            compressedSocket.setSoTimeout(WAIT_MS);
            try {
                byte[] first = roundTrip(compressedSocket, compressedFrame(
                        EMessageHandler.CMD_PB_WITHOUT_SEQ.type, innerBody(probeValueField())));
                assertEquals("发过压缩请求的连接必须收到压缩响应（响应跟随请求）",
                        (int) MessageTypes.COMPRESSED_ENVELOPE, (int) first[4]);
                assertEquals("压缩响应的内层类型必须仍是 2",
                        (int) EMessageHandler.CMD_PB_WITHOUT_SEQ.type, (int) first[5]);
                assertTrue("压缩响应必须比明文响应小（否则压缩没有意义）：compressed=" + first.length
                        + " plain=" + expectedPlain.length, first.length < expectedPlain.length);
                assertArrayEquals("压缩响应解开后必须与同一条请求的明文响应逐字节相同",
                        expectedPlain, unwrapCompressed(first));

                // 再发一条明文请求（同样是探针值）：这条连接已经"会压"了，响应仍然压 ——
                // 压缩是会话级的能力判定，一旦确认对端会解 103，就一直压（单向锁存，
                // 见 SessionImpl.peerSupportsCompression 的注释）。
                byte[] second = roundTrip(compressedSocket, probeRequestFrame());
                assertEquals("同一连接已确认支持 103 后，明文请求的响应也走压缩（单向锁存）",
                        (int) MessageTypes.COMPRESSED_ENVELOPE, (int) second[4]);
                assertArrayEquals("解开后必须仍是这条请求的正确响应",
                        expectedPlain, unwrapCompressed(second));
            } finally {
                compressedSocket.close();
            }
        } finally {
            transportManager.rollback();
            engine.getMessageHandlerFactory().rollback();
            engine.getExtensionManager().rollback();
        }
    }

    /**
     * 把收到的压缩响应解开成"等价明文帧"（{@code [len][type][body]}），便于与
     * {@link #responseFrame(int)} 直接比较。
     */
    private static byte[] unwrapCompressed(byte[] compressedFrame) throws Exception {
        int length = ((compressedFrame[0] & 0xFF) << 24) | ((compressedFrame[1] & 0xFF) << 16)
                | ((compressedFrame[2] & 0xFF) << 8) | (compressedFrame[3] & 0xFF);
        assertEquals("压缩响应长度前缀必须等于其后字节数", compressedFrame.length - 4, length);
        byte innerType = compressedFrame[5];
        int declared = ((compressedFrame[6] & 0xFF) << 24) | ((compressedFrame[7] & 0xFF) << 16)
                | ((compressedFrame[8] & 0xFF) << 8) | (compressedFrame[9] & 0xFF);
        java.util.zip.Inflater inflater = new java.util.zip.Inflater();
        byte[] body;
        try {
            inflater.setInput(compressedFrame, 10, compressedFrame.length - 10);
            body = new byte[declared];
            int produced = 0;
            while (produced < declared) {
                int n = inflater.inflate(body, produced, declared - produced);
                if (n == 0) {
                    break;
                }
                produced += n;
            }
            assertEquals("解压出的字节数必须等于声明值", declared, produced);
        } finally {
            inflater.end();
        }
        ByteBuffer out = ByteBuffer.allocate(4 + 1 + body.length);
        out.putInt(1 + body.length);
        out.put(innerType);
        out.put(body);
        return out.array();
    }

    /** 起一个只跑配置 / 扩展 / 处理器 / 传输这四个阶段的引擎（TCP 绑 0 端口）。 */
    private static GameServerEngine startEngine() throws Throwable {
        return startEngine(false);
    }

    /**
     * @param compressionEnabled 是否在端点写 {@code compression.enabled: true}；
     *                           {@code false} 时连 {@code compression} 段都不写（验证默认关闭）
     */
    private static GameServerEngine startEngine(boolean compressionEnabled) throws Throwable {
        Path baseDir = Files.createTempDirectory("xtpb-e2e-base");
        Path workspaceDir = Files.createTempDirectory("xtpb-e2e-workspace");
        Path protoDir = Files.createTempDirectory("xtpb-e2e-proto");
        // 真的测试样例（描述符集 + cmd 映射）—— 这就是启动脚本要注入的"proto 资源路径"的内容
        CmdWireFixture.write(protoDir);
        java.util.List<String> transportLines = new java.util.ArrayList<>();
        transportLines.add("transportEngines:");
        transportLines.add("  - className: \"" + TCPNettyEngine.class.getName() + "\"");
        transportLines.add("    port: 0");
        if (compressionEnabled) {
            transportLines.add("    compression:");
            transportLines.add("      enabled: true");
            // minBodyBytes 配 1：本用例的响应体只有几字节，不调低就永远走不到压缩分支
            transportLines.add("      minBodyBytes: 1");
            transportLines.add("      maxCompressBytes: 65536");
        }
        Files.writeString(baseDir.resolve("transport.yaml"),
                String.join("\n", transportLines), StandardCharsets.UTF_8);
        Files.writeString(baseDir.resolve("extension.yaml"), String.join("\n",
                "extensionFactory:",
                "  extensions:",
                "    - id: 1",
                "      className: \"" + CmdPbEndToEndExtension.class.getName() + "\"",
                ""), StandardCharsets.UTF_8);
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());
        System.setProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, protoDir.toString());
        System.setProperty(SystemPropertyKeys.PROTO_MAPPING_PATH, protoDir.toString());

        GameServerEngine engine = new GameServerEngine();
        engine.getConfig().execute();
        // 顺序即依赖：监听器在扩展的 setServerContext 里登记，而 CmdPb 处理器构造时要拿分发器。
        engine.getExtensionManager().execute();
        engine.getMessageHandlerFactory().execute();
        engine.getTransportManager().execute();
        return engine;
    }

    // ------------------------------------------------------------------
    // 线格式：请求与响应同布局（默认 enableCmdPbResponseWithSeq=false）
    //   [4字节总长][1字节类型][1字节 cmd 长][cmd][protobuf 载荷]
    // 总长 = 类型(1) + cmd 长(1) + cmd(3) + 载荷(2) = 7
    // ------------------------------------------------------------------

    /** 上行帧：{@code int32 value = 1} 取 {@code value} 的编码是 {@code tag 0x08 + varint}。 */
    private static byte[] requestFrame(int value) {
        return frame(varintField(value));
    }

    /** 探针请求帧（{@code value = 1000}）：响应带 512 字节 text，用来观察出站压缩。 */
    private static byte[] probeRequestFrame() {
        return frame(probeValueField());
    }

    /** 下行帧：同布局（{@code text} 是 proto3 默认空串，不会出现在字节里）。 */
    private static byte[] responseFrame(int value) {
        return frame(varintField(value));
    }

    private static byte[] varintField(int value) {
        assertTrue("本用例只发小于 128 的值（单字节 varint），实际=" + value, value >= 0 && value < 128);
        return new byte[]{0x08, (byte) value};
    }

    /**
     * 探针请求的 varint（{@code value = 1000} → {@code 0x08 0xE8 0x07}）。
     * <p>
     * 单独写一个方法是为了让"1000 的 varint 编码"只出现在一处 —— 手算出错的症状是
     * "服务端解出另一个值、响应里的 text 没被填"，看起来像压缩坏了。
     */
    private static byte[] probeValueField() {
        int value = CmdPbEndToEndExtension.COMPRESSION_PROBE_VALUE;
        assertTrue("探针值必须是需要多字节 varint 的值", value >= 128);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(0x08);
        int remaining = value;
        while (remaining >= 0x80) {
            out.write((remaining & 0x7F) | 0x80);
            remaining >>>= 7;
        }
        out.write(remaining);
        return out.toByteArray();
    }

    private static byte[] frame(byte[] payload) {
        byte[] cmd = CmdWireFixture.CMD.getBytes(StandardCharsets.US_ASCII);
        int bodyLength = 1 + 1 + cmd.length + payload.length;
        ByteBuffer buffer = ByteBuffer.allocate(4 + bodyLength);
        buffer.putInt(bodyLength);
        buffer.put(EMessageHandler.CMD_PB_WITHOUT_SEQ.type);
        buffer.put((byte) cmd.length);
        buffer.put(cmd);
        buffer.put(payload);
        return buffer.array();
    }

    /** 内层体（类型字节之后的那段）：{@code [1字节 cmd 长][cmd][载荷]}。 */
    private static byte[] innerBody(byte[] payload) {
        byte[] cmd = CmdWireFixture.CMD.getBytes(StandardCharsets.US_ASCII);
        ByteBuffer buffer = ByteBuffer.allocate(1 + cmd.length + payload.length);
        buffer.put((byte) cmd.length);
        buffer.put(cmd);
        buffer.put(payload);
        return buffer.array();
    }

    /**
     * 压缩帧：{@code [4字节总长][103][内层类型][4字节解压后长度][Deflate(内层体)]}。
     * <p>
     * 见 {@code docs/07-frame-compression.md} 第三节。
     */
    private static byte[] compressedFrame(byte innerType, byte[] innerBody) {
        Deflater deflater = new Deflater();
        byte[] compressed;
        try {
            deflater.setInput(innerBody);
            deflater.finish();
            byte[] scratch = new byte[innerBody.length + 64];
            int length = 0;
            while (!deflater.finished()) {
                length += deflater.deflate(scratch, length, scratch.length - length);
            }
            compressed = new byte[length];
            System.arraycopy(scratch, 0, compressed, 0, length);
        } finally {
            deflater.end();
        }
        // 线上"帧体" = [103][内层类型][解压后长度][压缩数据]，长度前缀只算这段，不含它自己那 4 字节
        int bodyLength = 1 + 1 + 4 + compressed.length;
        ByteBuffer buffer = ByteBuffer.allocate(4 + bodyLength);
        buffer.putInt(bodyLength);
        buffer.put(MessageTypes.COMPRESSED_ENVELOPE);
        buffer.put(innerType);
        buffer.putInt(innerBody.length);
        buffer.put(compressed);
        return buffer.array();
    }

    /** 发一帧、读一帧，返回<b>含 4 字节长度头</b>的完整响应字节（便于与 {@link #frame} 直接比对）。 */
    private static byte[] roundTrip(Socket socket, byte[] request) throws IOException {
        socket.getOutputStream().write(request);
        socket.getOutputStream().flush();

        InputStream in = socket.getInputStream();
        int bodyLength = readInt(in);
        assertTrue("响应长度不合理：" + bodyLength, bodyLength > 0 && bodyLength <= 4096);
        byte[] response = new byte[4 + bodyLength];
        writeInt(response, bodyLength);
        readFully(in, response, 4, bodyLength);
        return response;
    }

    private static int readInt(InputStream in) throws IOException {
        byte[] buffer = new byte[4];
        readFully(in, buffer, 0, buffer.length);
        return ((buffer[0] & 0xFF) << 24) | ((buffer[1] & 0xFF) << 16)
                | ((buffer[2] & 0xFF) << 8) | (buffer[3] & 0xFF);
    }

    private static void writeInt(byte[] target, int value) {
        target[0] = (byte) (value >>> 24);
        target[1] = (byte) (value >>> 16);
        target[2] = (byte) (value >>> 8);
        target[3] = (byte) value;
    }

    private static void readFully(InputStream in, byte[] buffer, int offset, int length) throws IOException {
        int read = 0;
        while (read < length) {
            int n = in.read(buffer, offset + read, length - read);
            if (n < 0) {
                throw new IOException("连接在读完 " + length + " 字节之前就关了（已读 " + read + "）");
            }
            read += n;
        }
    }
}
