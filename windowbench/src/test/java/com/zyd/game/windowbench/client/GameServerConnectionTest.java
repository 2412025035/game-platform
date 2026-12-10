package com.zyd.game.windowbench.client;

import com.zyd.game.windowbench.client.MessageCodec.Frame;
import org.junit.After;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 连接层回归：用内存回环载体 + 一个"替身服务器"把请求/响应关联、超时、断连、粘包/半包
 * 全部验证掉 —— <b>不需要真实游戏服</b>。
 * <p>
 * 这正是"载体可替换"设计的收益：把最容易出错的状态机逻辑（超时、断连、配对）
 * 在确定性环境里锁死，真实服务器上只剩"最后一公里"的验证。
 */
public class GameServerConnectionTest {

    /**
     * 替身服务器：与客户端对着同一套 {@link MessageCodec}，行为完全由用例控制。
     */
    private static final class StubServer implements Transport.ByteSink {
        private final MessageCodec.Decoder decoder = new MessageCodec.Decoder();
        private LoopbackTransport transport;
        /** 收到的请求（按到达顺序）。 */
        final List<Frame> received = new ArrayList<>();
        /** 要不要回应答；false 用来验证客户端超时。 */
        volatile boolean respond = true;
        /** 应答时故意改 cmd（验证"响应对不上就不算数"）。 */
        volatile String overrideResponseCmd;
        /** 每次投递的字节数上限（模拟半包）。 */
        volatile int chunk = Integer.MAX_VALUE;

        void attach(LoopbackTransport transport) {
            this.transport = transport;
            transport.setMaxDeliveryChunk(chunk);
        }

        /**
         * 服务端主动推一条消息（没有对应在途请求）。
         */
        void push(String cmd, byte[] payload) {
            // 主动推送不走 accept()，所以内容不会被加 "resp:" 前缀 —— 刻意与应答区分开
            transport.send(MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, cmd, payload));
        }

        @Override
        public void accept(byte[] bytes, int offset, int length) {
            decoder.append(bytes, offset, length);
            while (true) {
                Frame frame = decoder.next();
                if (frame == null) {
                    return;
                }
                received.add(frame);
                if (!respond) {
                    continue;
                }
                String cmd = overrideResponseCmd != null ? overrideResponseCmd : frame.cmd();
                // 回显载荷（前面加 "resp:" 便于断言往返成功）。
                // 必须按字节拼接，不能经过 String —— 否则高位字节会被 ASCII 编码吃掉，
                // 就测不出"载荷是二进制"这件事了。
                byte[] prefix = "resp:".getBytes(StandardCharsets.US_ASCII);
                byte[] body = frame.payload();
                byte[] echo = new byte[prefix.length + body.length];
                System.arraycopy(prefix, 0, echo, 0, prefix.length);
                System.arraycopy(body, 0, echo, prefix.length, body.length);
                transport.send(MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, cmd, echo));
            }
        }
    }

    private GameServerConnection client;

    /**
     * 客户端那一侧的载体：它记录了客户端<b>真实写出去的字节</b>
     * （{@link LoopbackTransport#sentBytes()}），是"压缩开关到底有没有改变上行字节"的唯一判据。
     * 只靠替身服务器解出来的帧看不出来 —— 压缩帧与明文帧解出来完全一样。
     */
    private LoopbackTransport clientSide;

    @After
    public void tearDown() {
        if (client != null) {
            client.close();
        }
    }

    /**
     * 建一条"客户端 ↔ 替身服务器"的回环连接。
     * <p>
     * 客户端必须先建出来才能拿到它的字节入口（{@code onBytes}），因此用 holder 数组中转 ——
     * 这类"回调互指"的接线是测试里唯一有点绕的地方。
     */
    private StubServer wireWith(StubServer server) throws Exception {
        GameServerConnection[] holder = new GameServerConnection[1];
        LoopbackTransport[] pair = LoopbackTransport.pair(server,
                (bytes, offset, length) -> holder[0].onBytes(bytes, offset, length));
        server.attach(pair[0]);
        clientSide = pair[1];
        holder[0] = new GameServerConnection(pair[1]);
        client = holder[0];
        client.connect();
        return server;
    }

    /**
     * 基本往返：请求的 cmd 与载荷要原样到达服务器，响应要回到正确的调用方。
     */
    @Test(timeout = 30_000L)
    public void shouldRoundTripRequestAndResponse() throws Exception {
        wireWith(new StubServer());
        Frame response = client.request("0_0", "login-payload".getBytes(StandardCharsets.US_ASCII),
                Duration.ofSeconds(5));
        assertNotNull(response);
        assertEquals("响应的 cmd 应保持为请求的 cmd", "0_0", response.cmd());
        assertEquals("resp:login-payload", new String(response.payload(), StandardCharsets.US_ASCII));
    }

    /**
     * 半包：替身服务器按 3 字节一片投递，连接层必须仍然能正确解析。
     * <p>
     * 真实网络下高频小包必然被拆分，这条不通过的话线上会看到大量"协议错位"。
     */
    @Test(timeout = 30_000L)
    public void shouldSurviveSplitDelivery() throws Exception {
        StubServer server = new StubServer();
        server.chunk = 3;
        wireWith(server);
        Frame response = client.request("0_1", "abcdefghij".getBytes(StandardCharsets.US_ASCII),
                Duration.ofSeconds(5));
        assertEquals("resp:abcdefghij", new String(response.payload(), StandardCharsets.US_ASCII));
    }

    /**
     * 服务器不回：必须<b>超时</b>，而不是永久阻塞。
     * <p>
     * 压测里最常见的事故就是"cmd 写错、服务端没注册"；没有超时的话虚拟玩家会静默挂死，
     * 表现为"承载量上不去"却查不出原因。
     */
    @Test(timeout = 30_000L)
    public void shouldTimeoutWhenServerDoesNotReply() throws Exception {
        StubServer server = new StubServer();
        server.respond = false;
        wireWith(server);

        try {
            client.request("9_9", new byte[0], Duration.ofMillis(200));
            fail("服务器不回应答时必须超时");
        } catch (TimeoutException expected) {
            assertTrue("错误信息应含 cmd 便于定位", expected.getMessage().contains("9_9"));
        }
        assertEquals("超时次数必须被计数", 1L, client.timeouts());
    }

    /**
     * 响应 cmd 对不上时，不能误配给在途请求 —— 必须计入"未匹配"。
     * <p>
     * 这是请求/响应关联最危险的失效模式：配错了会让调用方拿到<b>别人的结果</b>，
     * 数据全错却没有任何异常。
     */
    @Test(timeout = 30_000L)
    public void shouldNotMatchResponseWithDifferentCmd() throws Exception {
        StubServer server = new StubServer();
        server.overrideResponseCmd = "7_7";
        wireWith(server);

        try {
            client.request("0_0", new byte[]{1}, Duration.ofMillis(300));
            fail("cmd 不匹配的响应不应完成在途请求");
        } catch (TimeoutException expected) {
            // 预期：配不上就超时
        }
        assertEquals("对不上的响应必须计入未匹配", 1L, client.unansweredResponses());
    }

    /**
     * 未匹配消息的处理者应能收到服务端主动推送。
     */
    @Test(timeout = 30_000L)
    public void shouldDeliverUnsolicitedMessageToHandler() throws Exception {
        StubServer server = new StubServer();
        wireWith(server);

        List<Frame> pushed = new ArrayList<>();
        client.onUnsolicitedMessage(pushed::add);
        // 服务端主动推一条：没有对应在途请求
        server.push("99_99", "server-push".getBytes(StandardCharsets.US_ASCII));

        assertEquals("推送应交给处理者", 1, pushed.size());
        assertEquals("99_99", pushed.get(0).cmd());
        assertEquals("server-push", new String(pushed.get(0).payload(), StandardCharsets.US_ASCII));
    }

    /**
     * 关连接时所有在途请求必须立刻失败，而不是让调用方等到自己的超时。
     * <p>
     * 否则关服/断线时会有成百上千个虚拟玩家同时阻塞，压测进程迟迟退不出来。
     */
    @Test(timeout = 30_000L)
    public void shouldFailPendingRequestsOnClose() throws Exception {
        StubServer server = new StubServer();
        server.respond = false;
        wireWith(server);

        AtomicInteger failures = new AtomicInteger();
        Thread sender = new Thread(() -> {
            try {
                client.request("0_0", new byte[0], Duration.ofSeconds(30));
            } catch (Exception e) {
                failures.incrementAndGet();
            }
        });
        sender.start();
        Thread.sleep(200);   // 等它进入等待
        client.close();
        sender.join(5_000);
        assertEquals("关闭后不应继续等待", 1, failures.get());
        assertFalse("关闭后连接必须不可用", client.isActive());
    }

    /**
     * 载荷必须逐字节原样往返（不能被当成字符串或文本编码处理）。
     * <p>
     * PB 载荷里会出现任意字节（含 0x00 与高位字节），这条锁住"载荷是二进制"这个事实。
     */
    @Test(timeout = 30_000L)
    public void shouldPreserveBinaryPayload() throws Exception {
        wireWith(new StubServer());
        byte[] binary = new byte[256];
        for (int i = 0; i < binary.length; i++) {
            binary[i] = (byte) i;
        }
        // 替身服务器会加 "resp:" 前缀，所以只断言"服务器收到的载荷逐字节一致"
        Frame response = client.request("0_2", binary, Duration.ofSeconds(5));
        assertEquals(5 + binary.length, response.payloadLength());
        assertArrayEquals(binary,
                java.util.Arrays.copyOfRange(response.payload(), 5, response.payloadLength()));
    }

    /**
     * <b>默认必须关闭压缩</b>：不调 {@code compressionMinBodyBytes} 时，上行字节要与
     * {@link MessageCodec#encode} 逐字节一致。
     * <p>
     * <b>这条挡的是"顺手把默认改了"</b>：默认一旦不是 0，所有历史压测留底（字节数、吞吐、RTT）
     * 就与今天不可比，而报告上不会有任何提示。载荷取 4 KB 可压缩内容，是为了让"阈值被误设成
     * 512 之类"时一定会走到压缩分支 —— 用几十字节的载荷时这个错误测不出来。
     */
    @Test(timeout = 30_000L)
    public void defaultKeepsUplinkByteIdenticalToLegacy() throws Exception {
        wireWith(new StubServer());
        byte[] payload = new byte[4096];
        java.util.Arrays.fill(payload, (byte) 'a');
        Frame response = client.request("0_3", payload, Duration.ofSeconds(5));
        assertNotNull(response);

        byte[] sent = lastUplinkFrame();
        assertArrayEquals("默认（没调 setter）的上行帧必须与旧路径逐字节一致 —— 历史压测数据才可比",
                MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, "0_3", payload), sent);
        assertEquals("类型字节仍是 2（没被套上 103）",
                MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, sent[4]);
    }

    /**
     * 调了阈值之后，上行确实被压成 103，且往返仍然成功（服务端能解、客户端能配对）。
     * <p>
     * 这是 {@code --compress-min-bytes} 从参数走到线上的唯一证据：只断言"参数解析成功"时，
     * setter 没被 {@code request} 用上也不会红。
     */
    @Test(timeout = 30_000L)
    public void thresholdCompressesUplinkAndStillRoundTrips() throws Exception {
        wireWith(new StubServer());
        client.compressionMinBodyBytes(512);
        byte[] payload = new byte[4096];
        java.util.Arrays.fill(payload, (byte) 'a');
        Frame response = client.request("0_4", payload, Duration.ofSeconds(5));
        assertEquals("压缩后仍要拿到正确响应（服务端按明文帧回，客户端两种都能解）",
                "resp:" + new String(payload, StandardCharsets.US_ASCII),
                new String(response.payload(), StandardCharsets.US_ASCII));

        byte[] sent = lastUplinkFrame();
        assertEquals("4 KB 可压缩内容超过阈值 512，必须发 103 压缩帧",
                MessageCodec.TYPE_COMPRESSED_ENVELOPE, sent[4]);
        assertTrue("压缩帧必须比明文帧小（否则判据会回落，这条断言就没意义了）",
                sent.length < MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, "0_4", payload).length);
    }

    /** 客户端最后写出去的那一帧（本用例里一轮只有一个请求，所以它就是上行的全部）。 */
    private byte[] lastUplinkFrame() {
        List<byte[]> sent = clientSide.sentBytes();
        assertFalse("客户端必须真的写出过帧", sent.isEmpty());
        return sent.get(sent.size() - 1);
    }
}