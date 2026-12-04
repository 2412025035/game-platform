package com.zyd.game.engine.transport;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.handler.EMessageHandler;
import com.zyd.game.engine.message.cmd.CmdWireFixture;
import com.zyd.game.engine.transport.tcp.TCPNettyEngine;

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
        Path baseDir = Files.createTempDirectory("xtpb-e2e-base");
        Path workspaceDir = Files.createTempDirectory("xtpb-e2e-workspace");
        Path protoDir = Files.createTempDirectory("xtpb-e2e-proto");
        // 真的测试样例（描述符集 + cmd 映射）—— 这就是启动脚本要注入的"proto 资源路径"的内容
        CmdWireFixture.write(protoDir);
        Files.writeString(baseDir.resolve("transport.yaml"), String.join("\n",
                "transportEngines:",
                "  - className: \"" + TCPNettyEngine.class.getName() + "\"",
                "    port: 0",
                ""), StandardCharsets.UTF_8);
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
        // 必须用【引擎自己持有的】那个 TransportManager：扩展回包走的就是它
        // （自己 new 一个的话回包会打到空列表上被丢弃，现象与"没回包"一样，见 TransportManager 的注释）。
        TransportManager transportManager = engine.getTransportManager();
        transportManager.execute();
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

    // ------------------------------------------------------------------
    // 线格式：请求与响应同布局（默认 enableCmdPbResponseWithSeq=false）
    //   [4字节总长][1字节类型][1字节 cmd 长][cmd][protobuf 载荷]
    // 总长 = 类型(1) + cmd 长(1) + cmd(3) + 载荷(2) = 7
    // ------------------------------------------------------------------

    /** 上行帧：{@code int32 value = 1} 取 {@code value} 的编码是 {@code tag 0x08 + varint}。 */
    private static byte[] requestFrame(int value) {
        return frame(varintField(value));
    }

    /** 下行帧：同布局（{@code text} 是 proto3 默认空串，不会出现在字节里）。 */
    private static byte[] responseFrame(int value) {
        return frame(varintField(value));
    }

    private static byte[] varintField(int value) {
        assertTrue("本用例只发小于 128 的值（单字节 varint），实际=" + value, value >= 0 && value < 128);
        return new byte[]{0x08, (byte) value};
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
