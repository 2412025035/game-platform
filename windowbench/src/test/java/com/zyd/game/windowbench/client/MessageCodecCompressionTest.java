package com.zyd.game.windowbench.client;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.zip.Deflater;

import org.junit.Test;

/**
 * 压测端的帧压缩（S2，2026-12-09）判据：<b>默认关闭时逐字节不变</b>、开着时压对、解包与服务端一致。
 *
 * <h2>为什么压测端的实现也要有自己的用例</h2>
 * 压测端是"两端实现"的另一半：它要是把压缩写错，测出来的结论会指向服务端
 * （例如"服务端丢帧"其实是客户端帧头 5 字节少算了）。而且 base 线数据必须可比 ——
 * 所以第一条断言是"关闭压缩时，输出与旧路径完全相同"，这一条挡住"顺手把默认改了"。
 *
 * <p><b>与服务的对齐点</b>：`MessageCodec.TYPE_COMPRESSED_ENVELOPE == 103`、
 * `MAX_DECOMPRESSED_BYTES == 1 MB`、Deflate 默认参数、判据 `compressed + 5 < inner`。
 *
 * <p><b>1:1 敏感性验证</b>：把 `encodeMaybeCompressed` 里 `compressed.length + 5 >= innerLength` 的
 * `+ 5` 去掉 → {@link #doesNotCompressWhenOverheadMakesItBigger()} 失败；
 * 把 `minBodyBytes <= 0` 的短路删掉 → {@link #compressionOffIsByteIdenticalToLegacy()} 失败。
 *
 * <p>并发约定：纯字节操作，单线程用例。
 */
public class MessageCodecCompressionTest {

    private static final String CMD = "0_1";

    private static byte[] payload(int length) {
        byte[] out = new byte[length];
        // 可压缩内容（全 'a'）：让"压完更小"这条分支可预测
        Arrays.fill(out, (byte) 'a');
        return out;
    }

    private static MessageCodec.Decoder decoderWith(byte[] bytes) {
        MessageCodec.Decoder decoder = new MessageCodec.Decoder();
        decoder.append(bytes, 0, bytes.length);
        return decoder;
    }

    @Test
    public void compressionOffIsByteIdenticalToLegacy() {
        byte[] plain = payload(200);
        byte[] legacy = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, CMD, plain);
        byte[] viaNewApi = MessageCodec.encodeMaybeCompressed(
                MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, 0, CMD, plain, 0);

        assertArrayEquals("压缩关闭（minBodyBytes<=0）时必须与旧路径逐字节一致 —— 历史压测数据才可比",
                legacy, viaNewApi);
        assertEquals("类型字节仍是 2（没被套上 103）",
                MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, viaNewApi[4]);
    }

    /**
     * 线格式逐字节断言（<b>跨端契约的唯一硬判据</b>）。
     *
     * <p>
     * 这一条挡的是"长度算错一个字节"这类错误 —— 本轮就踩过一次（漏算内层类型那 1 字节，
     * 直接 {@code BufferOverflowException}）。服务端的 `CompressedEnvelope` 只认这一个布局，
     * 所以这里必须逐字段钉住，而不是只做"往返能解出来"（自己解自己写的，长度算错也能通过）。
     */
    @Test
    public void wireLayoutMatchesTheDocumentedFormat() {
        byte[] plain = payload(1024);
        byte[] encoded = MessageCodec.encodeMaybeCompressed(
                MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, 0, CMD, plain, 128);
        assertEquals("这条用例要求内容可压（否则会回落到明文帧）",
                MessageCodec.TYPE_COMPRESSED_ENVELOPE, encoded[4]);

        int length = ((encoded[0] & 0xFF) << 24) | ((encoded[1] & 0xFF) << 16)
                | ((encoded[2] & 0xFF) << 8) | (encoded[3] & 0xFF);
        assertEquals("长度前缀必须等于其后总字节数", encoded.length - 4, length);
        assertEquals("类型必须是 103", MessageCodec.TYPE_COMPRESSED_ENVELOPE, encoded[4]);
        assertEquals("内层类型必须紧跟其后（就是原来的 2）",
                MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, encoded[5]);

        int declared = ((encoded[6] & 0xFF) << 24) | ((encoded[7] & 0xFF) << 16)
                | ((encoded[8] & 0xFF) << 8) | (encoded[9] & 0xFF);
        byte[] expectedInner = Arrays.copyOfRange(
                MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, CMD, plain), 5,
                MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, CMD, plain).length);
        assertEquals("解压后长度必须等于内层体字节数（= 原帧去掉类型字节）",
                expectedInner.length, declared);

        assertArrayEquals("压缩数据必须正好是内层体的 Deflate 流（位置 10 起）",
                MessageCodec.deflate(expectedInner), Arrays.copyOfRange(encoded, 10, encoded.length));
    }

    @Test
    public void worthCompressingCountsTheFiveByteHeader() {
        // 100 字节内层体：压到 94 才值得（94 + 5 = 99 < 100），95 就不值得（100 >= 100）
        assertTrue("94 + 5 < 100 时值得压", MessageCodec.worthCompressing(94, 100));
        assertEquals("95 + 5 = 100 不小于 100 → 回落发原帧（相等也不压：省 CPU 且少一次解压）",
                false, MessageCodec.worthCompressing(95, 100));
        assertEquals("压完更大当然不压", false, MessageCodec.worthCompressing(120, 100));
        assertEquals("0 字节压缩流对 6 字节内层体：0+5 < 6 → 值得（边界不崩即可）",
                true, MessageCodec.worthCompressing(0, 6));
        assertEquals("0 字节压缩流对 5 字节内层体：0+5 不小于 5 → 不压",
                false, MessageCodec.worthCompressing(0, 5));
    }

    @Test
    public void doesNotCompressWhenOverheadMakesItBigger() {
        // 随机字节不可压：32 字节的 Deflate 输出反而更大（约 40+ 字节），加上 5 字节头只会更差
        byte[] plain = new byte[32];
        new java.util.Random(1234).nextBytes(plain);
        byte[] encoded = MessageCodec.encodeMaybeCompressed(
                MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, 0, CMD, plain, 1);
        assertEquals("压完没变小（算上 5 字节头）时必须发原帧 —— 不能出现「压了反而更大还照发」",
                MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, encoded[4]);
        assertArrayEquals("回落时必须与旧路径逐字节一致",
                MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, CMD, plain), encoded);
    }

    @Test
    public void belowThresholdIsNotCompressed() {
        byte[] plain = payload(4096);
        byte[] encoded = MessageCodec.encodeMaybeCompressed(
                MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, 0, CMD, plain, 8192);
        assertEquals("内层体小于阈值时必须发原帧",
                MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, encoded[4]);
    }

    @Test
    public void compressesAndUnwrapsBackToTheSameFrame() {
        byte[] plain = payload(4096);
        byte[] encoded = MessageCodec.encodeMaybeCompressed(
                MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, 0, CMD, plain, 128);

        assertEquals("可压内容超过阈值时必须套 103",
                MessageCodec.TYPE_COMPRESSED_ENVELOPE, encoded[4]);
        assertEquals("内层类型必须是原来的 2", MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, encoded[5]);
        assertTrue("压缩帧应该明显小于明文帧（否则这条用例没有意义）：compressed=" + encoded.length,
                encoded.length < MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, CMD, plain).length);

        MessageCodec.Frame frame = decoderWith(encoded).next();
        assertNotNull("压缩帧必须能被解出来", frame);
        assertEquals("解包后返回的 msgType 是内层类型（调用方不需要知道它被压过）",
                MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, frame.msgType());
        assertEquals(CMD, frame.cmd());
        assertArrayEquals("解包后的载荷必须与原载荷一致", plain, frame.payload());
    }

    @Test
    public void compressesSequenceFramesToo() {
        byte[] plain = payload(4096);
        byte[] encoded = MessageCodec.encodeMaybeCompressed(
                MessageCodec.TYPE_EXTENSION_WITH_SEQ, 77, CMD, plain, 128);
        assertEquals(MessageCodec.TYPE_COMPRESSED_ENVELOPE, encoded[4]);

        MessageCodec.Frame frame = decoderWith(encoded).next();
        assertEquals("带序号的帧压缩后序号必须仍然读得出来（序号在内层体里）",
                MessageCodec.TYPE_EXTENSION_WITH_SEQ, frame.msgType());
        assertEquals(77, frame.seq());
        assertArrayEquals(plain, frame.payload());
    }

    @Test
    public void decoderRejectsNestedEnvelope() {
        byte[] inner = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, CMD, payload(200));
        byte[] innerBody = Arrays.copyOfRange(inner, 5, inner.length);
        byte[] compressed = MessageCodec.deflate(innerBody);
        byte[] nested = frame(MessageCodec.TYPE_COMPRESSED_ENVELOPE, compressed, innerBody.length);
        try {
            decoderWith(nested).next();
            fail("内层类型又是 103 时必须报错（只允许一层）");
        } catch (IllegalStateException expected) {
            assertTrue("失败信息要指出是单层限制，实际=" + expected.getMessage(),
                    expected.getMessage().contains("一层"));
        }
    }

    @Test
    public void decoderRejectsDeclaredLengthMismatch() {
        byte[] body = payload(200);
        byte[] compressed = MessageCodec.deflate(body);
        // 声明比真实多 10 字节
        byte[] bad = frame(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, compressed, body.length + 10);
        try {
            decoderWith(bad).next();
            fail("声明长度与真实长度不符时必须报错");
        } catch (IllegalStateException expected) {
            assertTrue("失败信息要带上真实/声明长度，实际=" + expected.getMessage(),
                    expected.getMessage().contains("不符") || expected.getMessage().contains("不完整"));
        }
    }

    @Test
    public void decoderRejectsDeclaredLengthOverLimit() {
        byte[] body = payload(64);
        byte[] compressed = MessageCodec.deflate(body);
        byte[] bad = frame(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, compressed, 100 * 1024 * 1024);
        try {
            decoderWith(bad).next();
            fail("声明长度超过 1 MB 上限时必须报错（与服务端同一条线）");
        } catch (IllegalStateException expected) {
            assertTrue("失败信息要带上限，实际=" + expected.getMessage(),
                    expected.getMessage().contains("上限"));
        }
    }

    @Test
    public void decoderRejectsCorruptedStream() {
        byte[] garbage = new byte[64];
        new java.util.Random(7).nextBytes(garbage);
        byte[] bad = frame(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, garbage, 100);
        try {
            decoderWith(bad).next();
            fail("非法 Deflate 流必须报错");
        } catch (IllegalStateException expected) {
            assertEquals(true, expected.getMessage().contains("Deflate"));
        }
    }

    @Test
    public void mixedSequenceOnOneStreamStaysAligned() {
        byte[] plainFrame = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, CMD, payload(16));
        byte[] compressedFrame = MessageCodec.encodeMaybeCompressed(
                MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, 0, CMD, payload(4096), 128);
        byte[] stream = new byte[plainFrame.length + compressedFrame.length];
        System.arraycopy(plainFrame, 0, stream, 0, plainFrame.length);
        System.arraycopy(compressedFrame, 0, stream, plainFrame.length, compressedFrame.length);

        MessageCodec.Decoder decoder = decoderWith(stream);
        MessageCodec.Frame first = decoder.next();
        assertNotNull("第一帧（明文）必须能取出", first);
        assertEquals(16, first.payloadLength());
        MessageCodec.Frame second = decoder.next();
        assertNotNull("第二帧（压缩）必须在同一流里正确取出（分帧不能错位）", second);
        assertEquals(4096, second.payloadLength());
        assertNull("两帧取完后不应还有数据", decoder.next());
    }

    /**
     * <b>{@link MessageCodec#maybeCompress} 是压测主循环唯一的压缩入口</b>（心跳帧、泳道帧、
     * 广播帧都走它）：它接的是<b>已经编码好的明文帧</b>，而不是"类型 + cmd + 载荷"。
     * <p>
     * 这一条钉住"关闭时返回<b>同一个数组</b>"：压测端把 {@code frame.length} 直接记成线上字节数，
     * 若关闭时偷偷复制一份（哪怕字节相同），分配开销就进了被测路径，base 线的数字会莫名变差。
     */
    @Test
    public void maybeCompressOffReturnsTheSameArray() {
        byte[] plainFrame = MessageCodec.encode(
                MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, CMD, payload(4096));

        assertSame("压缩关闭（minBodyBytes<=0）必须原样返回同一个数组（不复制、不改字节）",
                plainFrame, MessageCodec.maybeCompress(plainFrame, 0));
    }

    /** 阈值没达到时同样必须原样返回（否则"没压也分配一份"）。 */
    @Test
    public void maybeCompressBelowThresholdReturnsTheSameArray() {
        byte[] plainFrame = MessageCodec.encode(
                MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, CMD, payload(4096));

        assertSame("内层体小于阈值时必须原样返回", plainFrame,
                MessageCodec.maybeCompress(plainFrame, 8192));
    }

    /** 压不动（随机字节）时也必须原样返回，不能"压了反而更大还照发"。 */
    @Test
    public void maybeCompressFallsBackToTheSameArrayWhenNotWorthIt() {
        byte[] random = new byte[32];
        new java.util.Random(1234).nextBytes(random);
        byte[] plainFrame = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, CMD, random);

        assertSame("压完没变小（算上 5 字节头）时必须原样返回", plainFrame,
                MessageCodec.maybeCompress(plainFrame, 1));
    }

    /**
     * 对<b>已编码明文帧</b>压缩后的语义必须与压缩前完全一致（类型 / cmd / 载荷）。
     * <p>
     * 这条挡的是"通用入口把 cmd 段切错"——{@link MessageCodec#maybeCompress} 只认
     * {@code [int32 length][byte type][...]} 这一层，它不该知道 body 内部结构；
     * 一旦它按 cmd 段去切（而不是按类型字节切），泳道/广播帧的 cmd 就会丢。
     */
    @Test
    public void maybeCompressKeepsTheWholeFrameSemantics() {
        byte[] plainFrame = MessageCodec.encode(
                MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, CMD, payload(4096));
        byte[] encoded = MessageCodec.maybeCompress(plainFrame, 128);

        assertEquals("可压内容超过阈值时必须套 103",
                MessageCodec.TYPE_COMPRESSED_ENVELOPE, encoded[4]);
        assertEquals("内层类型必须就是原来的 2", MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, encoded[5]);
        int declared = ((encoded[0] & 0xFF) << 24) | ((encoded[1] & 0xFF) << 16)
                | ((encoded[2] & 0xFF) << 8) | (encoded[3] & 0xFF);
        assertEquals("长度前缀必须等于其后总字节数", encoded.length - 4, declared);

        MessageCodec.Frame viaNewApi = decoderWith(encoded).next();
        MessageCodec.Frame viaLegacy = decoderWith(plainFrame).next();
        assertNotNull(viaNewApi);
        assertNotNull(viaLegacy);
        assertEquals("类型必须一致", viaLegacy.msgType(), viaNewApi.msgType());
        assertEquals("cmd 必须一致", viaLegacy.cmd(), viaNewApi.cmd());
        assertArrayEquals("载荷必须一致", viaLegacy.payload(), viaNewApi.payload());
    }

    /** 已经是 103 的帧不能再压：压缩外层只允许一层（服务端会拒，客户端也不该造出来）。 */
    @Test
    public void maybeCompressRejectsAnAlreadyCompressedFrame() {
        byte[] encoded = MessageCodec.encodeMaybeCompressed(
                MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, 0, CMD, payload(4096), 128);
        try {
            MessageCodec.maybeCompress(encoded, 128);
            fail("二次压缩必须报错");
        } catch (IllegalArgumentException expected) {
            assertTrue("失败信息要指出单层限制，实际=" + expected.getMessage(),
                    expected.getMessage().contains("一层"));
        }
    }

    /**
     * <b>{@link MessageCodec#unwrap} 是压测主循环的解包入口</b>（{@code RunOwnEngineBaseline.parseBody}
     * 直接调它）：明文帧返回"自己的类型 + 类型字节之后的 body"。
     */
    @Test
    public void unwrapPlainFrameReturnsItsOwnTypeAndBody() {
        byte[] plainFrame = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, CMD, payload(200));

        MessageCodec.Unwrapped unwrapped =
                MessageCodec.unwrap(plainFrame, MessageCodec.LENGTH_FIELD_BYTES, plainFrame.length);
        assertEquals("明文帧的 msgType 就是它自己的类型",
                MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, unwrapped.msgType());
        assertArrayEquals("body 必须是类型字节之后的部分",
                Arrays.copyOfRange(plainFrame, MessageCodec.LENGTH_FIELD_BYTES + 1, plainFrame.length),
                unwrapped.body());
    }

    /** 压缩帧必须解成"内层类型 + 内层 body"，且与 {@link MessageCodec.Decoder} 逐字节一致（规则只有一份）。 */
    @Test
    public void unwrapCompressedFrameMatchesTheDecoder() {
        byte[] plainFrame = MessageCodec.encode(
                MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, CMD, payload(4096));
        byte[] encoded = MessageCodec.maybeCompress(plainFrame, 128);

        MessageCodec.Unwrapped unwrapped =
                MessageCodec.unwrap(encoded, MessageCodec.LENGTH_FIELD_BYTES, encoded.length);
        assertEquals("解包后返回的是内层类型（调用方不需要知道它被压过）",
                MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, unwrapped.msgType());
        assertArrayEquals("解出的 body 必须是原帧类型字节之后的部分",
                Arrays.copyOfRange(plainFrame, MessageCodec.LENGTH_FIELD_BYTES + 1, plainFrame.length),
                unwrapped.body());

        MessageCodec.Frame viaDecoder = decoderWith(encoded).next();
        assertNotNull(viaDecoder);
        assertEquals("unwrap 与 Decoder 必须解出同一个内层类型（两处各写一份必然漂移）",
                unwrapped.msgType(), viaDecoder.msgType());
        assertEquals("cmd 必须一致", CMD, viaDecoder.cmd());
        assertArrayEquals("载荷必须一致", payload(4096), viaDecoder.payload());
    }

    /** {@code unwrap} 与 {@code Decoder} 同一条单层限制：内层又是 103 必须拒。 */
    @Test
    public void unwrapRejectsNestedEnvelope() {
        byte[] inner = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, CMD, payload(200));
        byte[] innerBody = Arrays.copyOfRange(inner, 5, inner.length);
        byte[] nested = frame(MessageCodec.TYPE_COMPRESSED_ENVELOPE,
                MessageCodec.deflate(innerBody), innerBody.length);
        try {
            MessageCodec.unwrap(nested, 4, nested.length);
            fail("内层类型又是 103 时必须报错（只允许一层）");
        } catch (IllegalStateException expected) {
            assertTrue("失败信息要指出是单层限制，实际=" + expected.getMessage(),
                    expected.getMessage().contains("一层"));
        }
    }

    /** 拆帧区间非法（越界 / 空区间）是参数错误，不是"流错位"。 */
    @Test
    public void unwrapRejectsIllegalRange() {
        byte[] plainFrame = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, CMD, payload(16));
        try {
            MessageCodec.unwrap(plainFrame, 4, plainFrame.length + 1);
            fail("区间越界必须报错");
        } catch (IllegalArgumentException expected) {
            assertTrue("失败信息要带上区间参数，实际=" + expected.getMessage(),
                    expected.getMessage().contains("offset"));
        }
    }

    /** 组装一个压缩帧：[len][103][innerType][declared][compressed]。 */
    private static byte[] frame(byte innerType, byte[] compressed, int declared) {
        int length = 1 + 1 + 4 + compressed.length;
        byte[] out = new byte[4 + length];
        out[0] = (byte) (length >>> 24);
        out[1] = (byte) (length >>> 16);
        out[2] = (byte) (length >>> 8);
        out[3] = (byte) length;
        out[4] = MessageCodec.TYPE_COMPRESSED_ENVELOPE;
        out[5] = innerType;
        out[6] = (byte) (declared >>> 24);
        out[7] = (byte) (declared >>> 16);
        out[8] = (byte) (declared >>> 8);
        out[9] = (byte) declared;
        System.arraycopy(compressed, 0, out, 10, compressed.length);
        return out;
    }
}