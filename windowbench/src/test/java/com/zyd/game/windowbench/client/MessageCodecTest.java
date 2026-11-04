package com.zyd.game.windowbench.client;

import com.zyd.game.windowbench.client.MessageCodec.Decoder;
import com.zyd.game.windowbench.client.MessageCodec.Frame;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 消息层编解码回归。
 * <p>
 * 这是压测端唯一"每个字节都要对"的地方，而它又可以脱离网络单测 —— 所以在接真实服务器之前，
 * 先把协议细节全部锁死在这里。这些用例同时充当**协议规格的可执行文档**：
 * 想知道某一字节是什么，看这里比看注释更可靠。
 */
public class MessageCodecTest {

    /**
     * 编码后的字节必须与手工按协议拼出来的完全一致。
     * <p>
     * 为什么要有这条"逐字节"断言：其它用例都是"编了解、解了编"的自洽检查，
     * 一旦编码和解码同时写错（例如都把长度前缀写成 2 字节），自洽检查会全部通过而不自知。
     * 只有把期望字节写死，才能发现"双方一起错"。
     */
    @Test
    public void shouldEncodeExactlyPerProtocolSpec() {
        byte[] payload = {0x08, 0x01, 0x12, 0x03, 'a', 'b', 'c'};   // 随便一段假 PB
        byte[] encoded = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, "0_0", payload);

        // length = 1(msgType) + 1(cmdLen) + 3("0_0") + 7(payload) = 12
        int expectedLength = 12;
        assertEquals("总长度 = 4 + length", 4 + expectedLength, encoded.length);
        assertEquals("长度前缀（大端 int32）", expectedLength,
                ((encoded[0] & 0xFF) << 24) | ((encoded[1] & 0xFF) << 16)
                        | ((encoded[2] & 0xFF) << 8) | (encoded[3] & 0xFF));
        assertEquals("msgType 必须紧跟长度字段", (byte) 2, encoded[4]);
        assertEquals("cmd 长度前缀固定 1 字节，值为 cmd 字节数", (byte) 3, encoded[5]);
        assertEquals("cmd 紧跟其后，ASCII", "0_0",
                new String(encoded, 6, 3, StandardCharsets.US_ASCII));
        assertArrayEquals("payload 紧跟 cmd", payload,
                java.util.Arrays.copyOfRange(encoded, 9, encoded.length));
    }

    /**
     * 一来一回必须还原。
     */
    @Test
    public void shouldRoundTripSingleFrame() {
        byte[] payload = "hello-protobuf".getBytes(StandardCharsets.UTF_8);
        Decoder decoder = new Decoder();
        decoder.append(MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, "0_1", payload), 0, 0
                + MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, "0_1", payload).length);

        Frame frame = decoder.next();
        assertNotNull(frame);
        assertEquals(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, frame.msgType());
        assertEquals("0_1", frame.cmd());
        assertArrayEquals(payload, frame.payload());
        assertNull("取完一帧后不应还有数据", decoder.next());
        assertEquals("缓存应被清空", 0, decoder.bufferedBytes());
    }

    /**
     * 半包：一条消息跨两次到达，第一次必须返回 null 而不是半条数据。
     * <p>
     * 这是压测最容易踩的坑 —— 真实网络下高频小包必然会拆开送达，
     * 若这里返回半条，后面所有消息都会错位。
     */
    @Test
    public void shouldWaitForIncompleteFrame() {
        byte[] payload = new byte[100];
        byte[] encoded = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, "1_2", payload);
        Decoder decoder = new Decoder();

        // 先喂前 10 字节：连 cmd 都没收全
        decoder.append(encoded, 0, 10);
        assertNull("数据不足时必须返回 null", decoder.next());
        assertEquals("已收字节必须缓存住", 10, decoder.bufferedBytes());

        // 再喂剩下的
        decoder.append(encoded, 10, encoded.length - 10);
        Frame frame = decoder.next();
        assertNotNull(frame);
        assertEquals("1_2", frame.cmd());
        assertEquals(100, frame.payloadLength());
    }

    /**
     * 粘包：一次到达三条消息（含一条带序号的），必须循环取出三条，且顺序与序号都不变。
     */
    @Test
    public void shouldSplitCoalescedFrames() {
        List<Frame> frames = List.of(
                new Frame(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, "0_0", new byte[]{1}),
                new Frame(MessageCodec.TYPE_EXTENSION_WITH_SEQ, 5, "0_1", new byte[]{2, 2}),
                new Frame(MessageCodec.TYPE_PING_PONG, "", new byte[]{3, 3, 3}));
        byte[] all = MessageCodec.encodeAll(frames);

        Decoder decoder = new Decoder();
        decoder.append(all, 0, all.length);

        for (Frame expected : frames) {
            Frame actual = decoder.next();
            assertNotNull("应能取出第 " + expected.cmd() + " 条", actual);
            assertEquals(expected.msgType(), actual.msgType());
            assertEquals("序号必须原样读回（混排时最容易在这里错位）", expected.seq(), actual.seq());
            assertEquals(expected.cmd(), actual.cmd());
            assertArrayEquals(expected.payload(), actual.payload());
        }
        assertNull("取完应返回 null", decoder.next());
    }

    /**
     * 半包 + 粘包混合：前一条的尾巴与后一条的头一起到达。
     * <p>
     * 这是真实网络下最常见的形态，也是"缓存 + 循环拆"必须一起做对的原因。
     */
    @Test
    public void shouldHandleHalfThenCoalesced() {
        byte[] first = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, "aa", new byte[]{9, 9});
        byte[] second = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, "bb", new byte[]{7});
        byte[] joined = new byte[first.length + second.length];
        System.arraycopy(first, 0, joined, 0, first.length);
        System.arraycopy(second, 0, joined, first.length, second.length);

        Decoder decoder = new Decoder();
        // 故意在第一条中间切断
        int cut = first.length - 1;
        decoder.append(joined, 0, cut);
        assertNull("第一条还没收全", decoder.next());

        decoder.append(joined, cut, joined.length - cut);
        assertEquals("aa", decoder.next().cmd());
        assertEquals("bb", decoder.next().cmd());
        assertNull(decoder.next());
    }

    /**
     * 带序号的帧：字节必须与协议规格逐字节一致（序号紧跟类型字段）。
     * <p>
     * 期望字节手写而不是从被测代码里抄：这条要能发现"encode 与 decode 一起写错"
     * （例如两边都把序号放在 cmd 之后），那种情况下自洽检查会全绿。
     * <pre>
     * [00 00 00 0B][04][00 00 00 07][03]["0_0"=30 5F 30][08 07]
     *   length=11   类型  序号=7       cmd 长   cmd           载荷
     * </pre>
     */
    @Test
    public void withSeqFrameHasExactBytes() {
        byte[] payload = {0x08, 0x07};
        byte[] encoded = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITH_SEQ, 7, "0_0", payload);

        byte[] expected = {
                0x00, 0x00, 0x00, 0x0B,
                0x04,
                0x00, 0x00, 0x00, 0x07,
                0x03, 0x30, 0x5F, 0x30,
                0x08, 0x07};
        assertArrayEquals("带序号帧的布局变了（序号必须在类型字段之后、cmd 长度之前）", expected, encoded);
        assertEquals("frameSize 必须与 encode 的实际长度一致",
                encoded.length, MessageCodec.frameSize(MessageCodec.TYPE_EXTENSION_WITH_SEQ, "0_0", payload.length));
    }

    /**
     * 带序号的帧必须能往返，且序号不能被丢掉。
     */
    @Test
    public void shouldRoundTripWithSeqFrame() {
        Decoder decoder = new Decoder();
        byte[] encoded = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITH_SEQ, 123456, "1_2",
                new byte[]{0x0A, 0x0B});
        decoder.append(encoded, 0, encoded.length);

        Frame frame = decoder.next();
        assertNotNull(frame);
        assertEquals(MessageCodec.TYPE_EXTENSION_WITH_SEQ, frame.msgType());
        assertEquals("序号必须原样读回", 123456, frame.seq());
        assertEquals("1_2", frame.cmd());
        assertArrayEquals(new byte[]{0x0A, 0x0B}, frame.payload());
        assertNull(decoder.next());
        assertEquals("缓存应被清空", 0, decoder.bufferedBytes());
    }

    /**
     * {@code msgType != 4} 时给非 0 序号必须直接报错。
     * <p>
     * 静默忽略会造出"类型说无序号、调用方以为有序号"的帧，症状是"序号对不上但没人报错"。
     */
    @Test
    public void withoutSeqEncodeRejectsNonZeroSeq() {
        try {
            MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, 1, "0_0", new byte[]{1});
            fail("无序号帧给了非 0 序号必须被拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue("错误信息应说明 msgType 与 seq 的矛盾",
                    expected.getMessage().contains("不带序号"));
        }
    }

    /**
     * 长度字段不足以容纳序号字段时必须报错，而不是越界或读出错位的 cmd。
     */
    @Test
    public void shouldRejectSeqFrameWithTruncatedSeqField() {
        // length=3（只够放类型 + 2 字节），但类型是 4 → 序号字段不完整
        byte[] broken = {0x00, 0x00, 0x00, 0x03, 0x04, 0x00, 0x00};
        Decoder decoder = new Decoder();
        decoder.append(broken, 0, broken.length);
        try {
            decoder.next();
            fail("序号字段不完整必须被拒绝");
        } catch (IllegalStateException expected) {
            assertTrue("错误信息应说明带序号帧长度不足",
                    expected.getMessage().contains("带序号的帧长度不足"));
        }
    }

    /**
     * 空载荷（心跳等）也必须能正确往返。
     */
    @Test
    public void shouldRoundTripEmptyPayload() {
        Decoder decoder = new Decoder();
        byte[] encoded = MessageCodec.encode(MessageCodec.TYPE_PING_PONG, "", new byte[0]);
        decoder.append(encoded, 0, encoded.length);
        Frame frame = decoder.next();
        assertNotNull(frame);
        assertEquals(MessageCodec.TYPE_PING_PONG, frame.msgType());
        assertEquals("", frame.cmd());
        assertEquals(0, frame.payloadLength());
    }

    /**
     * 非法长度必须立刻报错，而不是"悄悄等更多数据"。
     * <p>
     * 流一旦错位，继续等只会让错误越滚越大；快速失败能让上层立刻断连重连。
     */
    @Test
    public void shouldFailFastOnInvalidLength() {
        Decoder decoder = new Decoder();
        decoder.append(new byte[]{0, 0, 0, 0, 2, 3, '0', '_', '0'}, 0, 9);
        try {
            decoder.next();
            fail("长度为 0 必须被拒绝");
        } catch (IllegalStateException expected) {
            assertTrue("错误信息应含非法长度值", expected.getMessage().contains("非法长度字段"));
        }
    }

    /**
     * 超过上限的包必须在发送侧就被拦住。
     * <p>
     * 服务端收到超限包会直接断连；在发送侧拦住能把问题定位到"这条消息太大了"，
     * 而不是留下一堆"连着连着就断了"的悬案。
     */
    @Test
    public void shouldRejectOversizedPacketWhenEncoding() {
        byte[] huge = new byte[MessageCodec.MAX_PACKET_BYTES];
        try {
            MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, "0_0", huge);
            fail("超过上限的包必须被拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue("错误信息应说明超限", expected.getMessage().contains("超过上限"));
        }
    }

    /**
     * 重置后不得把上一个连接的残字节当成新消息。
     * <p>
     * 断线重连场景：上半条消息的残字节必须丢掉，否则重连后第一条就被解析错。
     */
    @Test
    public void shouldDropResidueAfterReset() {
        byte[] encoded = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, "0_0", new byte[]{1, 2, 3});
        Decoder decoder = new Decoder();
        decoder.append(encoded, 0, 5);
        assertEquals(5, decoder.bufferedBytes());

        decoder.reset();
        assertEquals(0, decoder.bufferedBytes());
        assertNull(decoder.next());

        // 重置后仍能正常解析新连接的数据
        decoder.append(encoded, 0, encoded.length);
        assertNotNull(decoder.next());
    }
}
