package com.zyd.game.engine.transport;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Random;
import java.util.zip.Deflater;

import org.junit.Test;

import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.message.MessageTypes;

/**
 * 帧压缩 S1 的<b>解包判据</b>（backlog 第 14b 条，2026-12-09）。
 *
 * <h2>它守什么</h2>
 * 服务端"能收压缩帧"这件事本身不改变现有行为，所以真正要守的是<b>拒绝规则</b>——
 * 一个能解压的实现如果边界写错，代价是"解压炸弹把进程内存打爆"或"声明长度变成分配提示"：
 * <ul>
 *   <li>单层：内层类型仍是 103 必须拒绝（否则压缩套压缩可以指数放大）；</li>
 *   <li>上限：声明长度 &gt; 1 MB 必须<b>在分配与解压之前</b>拒绝；</li>
 *   <li>诚实：解到声明长度未结束 / 未装满就结束，都要拒绝；</li>
 *   <li>截断与损坏：返回 {@code null} 而不是抛异常（调用方按"丢一帧"处理）。</li>
 * </ul>
 *
 * <p><b>1:1 敏感性验证</b>：把 {@code unwrap} 里的 {@code declared > limit} 判断删掉 →
 * {@link #declaredLengthOverLimitIsRejectedBeforeInflating()} 失败；
 * 把 {@code innerType == COMPRESSED_ENVELOPE} 判断删掉 →
 * {@link #nestedEnvelopeIsRejected()} 失败；把"装满但未结束"分支删掉 →
 * {@link #declaredShorterThanActualIsRejected()} 失败。
 *
 * <p>并发约定：纯静态方法，用例单线程。
 */
public class CompressedEnvelopeTest {

    /** 压缩帧的帧体：内层类型 + 声明长度 + Deflate 数据。 */
    private static byte[] envelope(byte innerType, int declared, byte[] compressed) {
        byte[] body = new byte[CompressedEnvelope.HEADER_BYTES + compressed.length];
        body[0] = innerType;
        body[1] = (byte) (declared >>> 24);
        body[2] = (byte) (declared >>> 16);
        body[3] = (byte) (declared >>> 8);
        body[4] = (byte) declared;
        System.arraycopy(compressed, 0, body, CompressedEnvelope.HEADER_BYTES, compressed.length);
        return body;
    }

    private static byte[] deflate(byte[] plain) {
        Deflater deflater = new Deflater();
        try {
            deflater.setInput(plain);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            while (!deflater.finished()) {
                int n = deflater.deflate(buffer);
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    private static CompressedEnvelope.Decoded unwrap(byte[] body) {
        return CompressedEnvelope.unwrap(new MyByteBuffer(body), CompressedEnvelope.DEFAULT_MAX_PLAIN_BYTES);
    }

    @Test
    public void roundTripKeepsInnerTypeAndBytes() {
        byte[] plain = "hello-compressed-world".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        CompressedEnvelope.Decoded decoded =
                unwrap(envelope((byte) 4, plain.length, deflate(plain)));

        assertEquals("内层类型必须原样返回", 4, decoded.type());
        assertEquals("明文长度必须等于声明值", plain.length, decoded.plainBytes());
        MyByteBuffer body = decoded.body();
        byte[] actual = new byte[body.readableBytes()];
        for (int i = 0; i < actual.length; i++) {
            actual[i] = body.get();
        }
        assertArrayEquals("解压出的字节必须与原明文一致", plain, actual);
    }

    @Test
    public void emptyBodyIsAccepted() {
        CompressedEnvelope.Decoded decoded = unwrap(envelope((byte) 3, 0, deflate(new byte[0])));
        assertEquals("空消息体是合法的（0 字节明文 + 已结束的流）", 0, decoded.plainBytes());
        assertEquals(0, decoded.body().readableBytes());
    }

    @Test
    public void nestedEnvelopeIsRejected() {
        byte[] plain = new byte[]{1, 2, 3};
        assertNull("内层类型仍是 103 时必须拒绝（防压缩套压缩放大）",
                unwrap(envelope(MessageTypes.COMPRESSED_ENVELOPE, plain.length, deflate(plain))));
    }

    @Test
    public void declaredLengthOverLimitIsRejectedBeforeInflating() {
        // 只给 5 字节头部 + 极少数据，但声明 100 MB：必须在分配之前就拒绝，不能先去 new byte[100MB]
        byte[] body = envelope((byte) 4, 100 * 1024 * 1024, new byte[]{1, 2, 3});
        long startedNS = System.nanoTime();
        assertNull("声明长度超过上限必须拒绝", unwrap(body));
        long elapsedMS = (System.nanoTime() - startedNS) / 1_000_000L;
        assertEquals("上限判断必须先于分配/解压（否则这里会 OOM 或明显变慢）", 0, elapsedMS);
    }

    @Test
    public void declaredShorterThanActualIsRejected() {
        byte[] plain = new byte[4096];
        Arrays.fill(plain, (byte) 'a');
        byte[] compressed = deflate(plain);
        // 声明只有 16 字节，实际能解出 4096：装满后流还没结束 → 拒绝
        assertNull("声明长度小于真实长度必须拒绝（否则多出来的数据会被静默丢弃）",
                unwrap(envelope((byte) 4, 16, compressed)));
    }

    @Test
    public void declaredLongerThanActualIsRejected() {
        byte[] plain = new byte[]{9, 9, 9};
        assertNull("声明长度大于真实长度必须拒绝（截断的流不能当成合法帧）",
                unwrap(envelope((byte) 4, 16, deflate(plain))));
    }

    @Test
    public void truncatedStreamIsRejected() {
        byte[] plain = new byte[2048];
        Arrays.fill(plain, (byte) 'b');
        byte[] compressed = deflate(plain);
        byte[] truncated = Arrays.copyOf(compressed, Math.max(1, compressed.length / 2));
        assertNull("数据被截断时必须拒绝（Inflater 返回 0 但未结束）",
                unwrap(envelope((byte) 4, plain.length, truncated)));
    }

    @Test
    public void corruptedStreamIsRejected() {
        Random random = new Random(12345);
        byte[] garbage = new byte[64];
        random.nextBytes(garbage);
        assertNull("非法 Deflate 流必须拒绝而不是抛异常（抛出去会关掉整条连接）",
                unwrap(envelope((byte) 4, 100, garbage)));
    }

    @Test
    public void headerTooShortIsRejected() {
        assertNull("帧体不足 5 字节头时必须拒绝", unwrap(new byte[]{4, 1, 2}));
    }

    @Test
    public void decompressionBombStopsAtDeclaredLength() {
        // 1 MB 全是同一个字节：压缩后只有几百字节，但解出来是 1 MB（正好在上限内）
        byte[] plain = new byte[CompressedEnvelope.DEFAULT_MAX_PLAIN_BYTES];
        Arrays.fill(plain, (byte) 0);
        byte[] compressed = deflate(plain);
        long startedNS = System.nanoTime();
        CompressedEnvelope.Decoded decoded = unwrap(envelope((byte) 4, plain.length, compressed));
        assertEquals("上限内的合法帧必须能解开", plain.length, decoded.plainBytes());
        long elapsedMS = (System.nanoTime() - startedNS) / 1_000_000L;
        // 1 MB 解压在现代机器上是毫秒级；这里只挡"退化成正则思路/无限循环"的实现
        assertEquals("1 MB 解压不应超过 200ms（超过说明实现有问题）", true, elapsedMS < 200);
    }
}
