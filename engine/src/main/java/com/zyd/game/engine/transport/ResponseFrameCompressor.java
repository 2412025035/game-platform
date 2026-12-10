package com.zyd.game.engine.transport;

import java.util.zip.Deflater;

import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.transport.compression.CompressionConfig;

/**
 * 出站压缩：把一帧（{@code [int32 len][byte type][body]}）改写成压缩外层（帧压缩 S3，2026-12-09）。
 *
 * <h2>为什么单独一个类</h2>
 * 这段逻辑要能<b>不起服务器</b>地测：输入一帧字节、输出一帧字节（或 {@code null} 表示"不值得压"）。
 * 放进 {@code AbstractTransportEngine} 就只能靠真连接覆盖，而"回落判据"这类边界恰恰是
 * 真连接最难断言的部分。
 *
 * <h2>两条判据（各对应一条用例）</h2>
 * <ul>
 *   <li><b>不值得压就回落</b>：{@code compressed + 5 >= body} 时返回 {@code null}，
 *       调用方发原帧。用 {@code compressed < body} 会出现"压完更大还照发"；</li>
 *   <li><b>区间由配置定</b>：小于 {@code minBodyBytes}（头开销不划算）或大于
 *       {@code maxCompressBytes}（同步压缩会卡 EventLoop）都不压。</li>
 * </ul>
 *
 * <p>
 * 并发约定：无状态静态方法；{@link Deflater} <b>每次新建</b>（不复用），可从任意 IO 线程调用。
 * 每线程缓存一个 {@code Deflater} 能省一次分配，但要多管 {@code reset()} 与 {@code end()}，
 * 在"只有压缩会话才走这里"的前提下不值得。
 */
final class ResponseFrameCompressor {

    /** 压缩外层头部：1 内层类型 + 4 解压后长度。 */
    static final int HEADER_BYTES = 5;

    private ResponseFrameCompressor() {
    }

    /**
     * 尝试把一帧压成压缩外层。
     *
     * @param frame 完整帧 {@code [int32 len][byte type][body]}（不会被修改）
     * @param config 端点压缩配置
     * @return 新的完整帧（{@code [int32 len'][103][type][int32 bodyLen][deflate]}）；
     *         {@code null} = 不压（未启用 / 不在区间 / 压完没变小）
     */
    static byte[] compressIfWorth(byte[] frame, CompressionConfig config) {
        if (frame == null || config == null || !config.enabled()) {
            return null;
        }
        if (frame.length < 5) {
            // [len4][type1] 是最小帧；连类型都没有说明调用方给错了
            return null;
        }
        int bodyLength = frame.length - 5;
        if (!config.shouldAttempt(bodyLength)) {
            return null;
        }
        byte innerType = frame[4];
        if (innerType == MessageTypes.COMPRESSED_ENVELOPE) {
            // 已经是压缩帧（理论上不会走到：响应由引擎生成），再套一层会被对端拒绝
            return null;
        }
        byte[] compressed = deflate(frame, 5, bodyLength, config.level());
        if (!worthCompressing(compressed.length, bodyLength)) {
            return null;
        }
        int newBodyLength = 1 + HEADER_BYTES + compressed.length;
        byte[] out = new byte[4 + newBodyLength];
        writeInt(out, 0, newBodyLength);
        out[4] = MessageTypes.COMPRESSED_ENVELOPE;
        out[5] = innerType;
        writeInt(out, 6, bodyLength);
        System.arraycopy(compressed, 0, out, 10, compressed.length);
        return out;
    }

    /**
     * 压完是否值得发压缩帧（<b>纯函数</b>，边界可直接单测）。
     *
     * <p>
     * 判据必须是 {@code compressedLen + HEADER_BYTES < bodyLength}：压缩外层比原帧多
     * "内层类型(1) + 解压后长度(4)"这 5 字节，漏掉它就会出现"压了反而更大还照发"，
     * 而这条判断在<b>每次响应</b>的热路径上。
     *
     * <p>
     * 相等也不压（用 {@code >=} 回落）：字节数一样时发原帧更省 CPU，对端也少一次解压。
     *
     * @param compressedLen Deflate 之后的字节数
     * @param bodyLength    原消息体字节数
     */
    static boolean worthCompressing(int compressedLen, int bodyLength) {
        return compressedLen + HEADER_BYTES < bodyLength;
    }

    private static byte[] deflate(byte[] source, int offset, int length, int level) {
        Deflater deflater = new Deflater(level);
        try {
            deflater.setInput(source, offset, length);
            deflater.finish();
            // 上界用 length（压缩率 <1 时不会超过它；真超了 expand 也只是多拷一次）
            byte[] buffer = new byte[Math.max(64, length)];
            int produced = 0;
            while (!deflater.finished()) {
                if (produced == buffer.length) {
                    byte[] bigger = new byte[buffer.length * 2];
                    System.arraycopy(buffer, 0, bigger, 0, produced);
                    buffer = bigger;
                }
                produced += deflater.deflate(buffer, produced, buffer.length - produced);
            }
            byte[] out = new byte[produced];
            System.arraycopy(buffer, 0, out, 0, produced);
            return out;
        } finally {
            deflater.end();
        }
    }

    private static void writeInt(byte[] target, int offset, int value) {
        target[offset] = (byte) (value >>> 24);
        target[offset + 1] = (byte) (value >>> 16);
        target[offset + 2] = (byte) (value >>> 8);
        target[offset + 3] = (byte) value;
    }
}
