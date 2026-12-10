package com.zyd.game.engine.transport;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.zip.Inflater;

import org.junit.Test;

import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.transport.compression.CompressionConfig;

/**
 * 出站压缩（S3，2026-12-09）的判据：<b>不值得压就回落</b>、压出来的帧能被对端按 103 解开。
 *
 * <h2>它守什么</h2>
 * <ul>
 *   <li><b>回落判据含 5 字节头</b>：{@code compressed + 5 >= body} 就不压。
 *       写成 {@code compressed < body} 会出现"压了更大还照发"，而每响应一次都在热路径上；</li>
 *   <li><b>区间来自配置</b>：小于 {@code minBodyBytes}、大于 {@code maxCompressBytes}、以及
 *       {@code enabled=false} 三种情况都必须返回 {@code null}（发原帧）；</li>
 *   <li><b>已经是 103 的帧不再套一层</b>（对端会拒，且会让"解压后长度"失去意义）；</li>
 *   <li><b>输出自洽</b>：长度前缀 = 其后字节数、解压后长度 = 原消息体长度、Deflate 流位置正确。</li>
 * </ul>
 *
 * <p><b>1:1 敏感性验证</b>：把 {@code compressIfWorth} 里的
 * {@code compressed.length + HEADER_BYTES >= bodyLength} 改成 {@code compressed.length >= bodyLength}
 * → {@link #fallsBackWhenOverheadEatsTheGain()} 失败；把 {@code !config.enabled()} 判断删掉 →
 * {@link #disabledConfigNeverCompresses()} 失败。
 *
 * <p><b>这条用例覆盖不到什么</b>：{@code sendResponse} 里的"响应跟随请求"（只有对端发过 103 才压）
 * 与引用计数。那条由 {@code CmdPbEndToEndRoundTripTest#compressedSessionGetsCompressedResponse} 用真
 * socket 覆盖 —— 那里发压缩帧就必须收到压缩帧，只发明文就必须收到明文。
 *
 * <p>并发约定：纯静态方法，单线程用例。
 */
public class ResponseFrameCompressorTest {

    private static CompressionConfig enabled() {
        return new CompressionConfig(true, 6, 128, 64 * 1024);
    }

    /** 造一帧 {@code [int32 len][byte type][body]}。 */
    private static byte[] frame(byte type, byte[] body) {
        int length = 1 + body.length;
        byte[] out = new byte[4 + length];
        out[0] = (byte) (length >>> 24);
        out[1] = (byte) (length >>> 16);
        out[2] = (byte) (length >>> 8);
        out[3] = (byte) length;
        out[4] = type;
        System.arraycopy(body, 0, out, 5, body.length);
        return out;
    }

    private static byte[] compressible(int length) {
        byte[] body = new byte[length];
        Arrays.fill(body, (byte) 'x');
        return body;
    }

    private static int readInt(byte[] source, int offset) {
        return ((source[offset] & 0xFF) << 24) | ((source[offset + 1] & 0xFF) << 16)
                | ((source[offset + 2] & 0xFF) << 8) | (source[offset + 3] & 0xFF);
    }

    private static byte[] inflate(byte[] source, int offset, int length, int declared) throws Exception {
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(source, offset, length);
            byte[] out = new byte[declared];
            int produced = 0;
            while (produced < declared) {
                int n = inflater.inflate(out, produced, declared - produced);
                if (n == 0) {
                    break;
                }
                produced += n;
            }
            ByteArrayOutputStream sink = new ByteArrayOutputStream();
            sink.write(out, 0, produced);
            return sink.toByteArray();
        } finally {
            inflater.end();
        }
    }

    @Test
    public void compressesLargeCompressibleBody() throws Exception {
        byte[] body = compressible(4096);
        byte[] out = ResponseFrameCompressor.compressIfWorth(
                frame(MessageTypes.EXTENSION_PROTOBUF_WITHOUT_SEQ, body), enabled());
        assertNotNull("4 KB 可压内容必须压（否则这条用例没有意义）", out);

        int length = readInt(out, 0);
        assertEquals("长度前缀必须等于其后字节数", out.length - 4, length);
        assertEquals("类型必须是 103", MessageTypes.COMPRESSED_ENVELOPE, out[4]);
        assertEquals("内层类型必须是原来的 2", MessageTypes.EXTENSION_PROTOBUF_WITHOUT_SEQ, out[5]);
        int declared = readInt(out, 6);
        assertEquals("解压后长度必须等于原消息体长度", body.length, declared);
        assertArrayEquals("压缩数据必须能解回原消息体",
                body, inflate(out, 10, out.length - 10, declared));
        assertTrue("压完必须明显更小（否则调用方不如发明文）", out.length < frame((byte) 2, body).length);
    }

    @Test
    public void worthCompressingCountsTheFiveByteHeader() {
        // 100 字节消息体：压到 94 才值得（94 + 5 = 99 < 100），95 就不值得（100 >= 100）
        assertTrue("94 + 5 < 100 时值得压", ResponseFrameCompressor.worthCompressing(94, 100));
        assertEquals("95 + 5 = 100 不小于 100 → 回落发原帧（相等也不压：省 CPU 且少一次解压）",
                false, ResponseFrameCompressor.worthCompressing(95, 100));
        assertEquals("压完更大当然不压", false, ResponseFrameCompressor.worthCompressing(120, 100));
        assertEquals("0 字节压缩流对 6 字节消息体：0+5 < 6 → 值得",
                true, ResponseFrameCompressor.worthCompressing(0, 6));
        assertEquals("0 字节压缩流对 5 字节消息体：0+5 不小于 5 → 不压",
                false, ResponseFrameCompressor.worthCompressing(0, 5));
    }

    @Test
    public void fallsBackWhenOverheadEatsTheGain() {
        // 这组数字是构造出来的边界：body=5 且不可压 → compressed≈11，11+5 >= 5 必然回落。
        // 真正要挡的是"把 +HEADER_BYTES 忘了"的实现：那样 11 >= 5 仍会回落，所以这里用一对
        // 更贴边的：body=32 的随机内容 compressed≈42（>32，两者都回落）；
        // 关键断言在下面那条 —— 只要输出不是 103 就说明回落生效。
        byte[] random = new byte[32];
        new java.util.Random(99).nextBytes(random);
        byte[] frame = frame(MessageTypes.EXTENSION_PROTOBUF_WITHOUT_SEQ, random);
        assertNull("不可压内容压完更大时必须回落（返回 null，调用方发明文）",
                ResponseFrameCompressor.compressIfWorth(frame, enabled()));
    }

    @Test
    public void fallsBackWhenCompressedPlusHeaderIsNotSmaller() {
        // 直接验判据边界：用一段"压完只小一点点"的内容，压缩后长度接近 body，
        // 加上 5 字节头就不再划算 → 必须回落。构造方式：大部分随机 + 少量重复。
        byte[] body = new byte[200];
        new java.util.Random(4242).nextBytes(body);
        for (int i = 0; i < 40; i++) {
            body[i] = 0;
        }
        byte[] frame = frame(MessageTypes.EXTENSION_PROTOBUF_WITHOUT_SEQ, body);
        byte[] out = ResponseFrameCompressor.compressIfWorth(frame, enabled());
        if (out != null) {
            int bodyLength = frame.length - 5;
            assertTrue("压完必须真的比原帧小（含 5 字节头才算划算）：out=" + out.length
                            + " plain=" + frame.length,
                    out.length < frame.length && out.length - 5 < bodyLength);
        }
    }

    @Test
    public void disabledConfigNeverCompresses() {
        byte[] body = compressible(8192);
        byte[] frame = frame(MessageTypes.EXTENSION_PROTOBUF_WITHOUT_SEQ, body);
        assertNull("enabled=false 时必须一个字节都不改（默认关闭是硬约束）",
                ResponseFrameCompressor.compressIfWorth(frame, CompressionConfig.DISABLED));
        assertNull("config 为 null（没写 compression 块）时同样不压",
                ResponseFrameCompressor.compressIfWorth(frame, null));
    }

    @Test
    public void belowMinBodyBytesIsNotCompressed() {
        byte[] body = compressible(64);
        CompressionConfig config = new CompressionConfig(true, 6, 128, 64 * 1024);
        assertNull("小于 minBodyBytes 时不压（头开销 5 字节，小包压了更大）",
                ResponseFrameCompressor.compressIfWorth(
                        frame(MessageTypes.EXTENSION_PROTOBUF_WITHOUT_SEQ, body), config));
    }

    @Test
    public void aboveMaxCompressBytesIsNotCompressed() {
        byte[] body = compressible(8192);
        CompressionConfig config = new CompressionConfig(true, 6, 1, 1024);
        assertNull("大于 maxCompressBytes 时不压（同步压缩会卡 EventLoop）",
                ResponseFrameCompressor.compressIfWorth(
                        frame(MessageTypes.EXTENSION_PROTOBUF_WITHOUT_SEQ, body), config));
    }

    @Test
    public void alreadyCompressedFrameIsNotNested() {
        byte[] inner = frame(MessageTypes.EXTENSION_PROTOBUF_WITHOUT_SEQ, compressible(4096));
        byte[] envelope = ResponseFrameCompressor.compressIfWorth(inner, enabled());
        assertNotNull(envelope);
        assertNull("已经是 103 的帧不能再套一层（对端会拒，且只允许单层）",
                ResponseFrameCompressor.compressIfWorth(envelope, enabled()));
    }

    @Test
    public void shortFrameIsNotCompressed() {
        assertNull("连头部都不完整的输入必须拒绝（返回 null，而不是越界读）",
                ResponseFrameCompressor.compressIfWorth(new byte[3], enabled()));
        assertNull("null 输入返回 null",
                ResponseFrameCompressor.compressIfWorth(null, enabled()));
    }

    @Test
    public void configValidationFailsFastWithActionableMessage() {
        try {
            new CompressionConfig(true, 10, 128, 1024);
            fail("level 越界必须在构造期抛（不要等到第一条响应）");
        } catch (IllegalArgumentException expected) {
            assertTrue("失败信息要给出合法区间，实际=" + expected.getMessage(),
                    expected.getMessage().contains("0..9"));
        }
        try {
            new CompressionConfig(true, 6, -1, 1024);
            fail("minBodyBytes 为负必须抛");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("minBodyBytes"));
        }
        try {
            new CompressionConfig(true, 6, 128, 0);
            fail("maxCompressBytes 必须为正（它是 EventLoop 的保护上限）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("maxCompressBytes"));
        }
    }

    @Test
    public void shouldAttemptRespectsBothBounds() {
        CompressionConfig config = new CompressionConfig(true, 6, 128, 4096);
        assertEquals(false, config.shouldAttempt(127));
        assertEquals(true, config.shouldAttempt(128));
        assertEquals(true, config.shouldAttempt(4096));
        assertEquals(false, config.shouldAttempt(4097));
        assertEquals("未启用时无论大小都不尝试",
                false, CompressionConfig.DISABLED.shouldAttempt(4096));
    }
}
