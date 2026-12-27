package com.zyd.game.engine.transport;

import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.message.MessageTypes;

/**
 * 压缩外层（类型 {@link MessageTypes#COMPRESSED_ENVELOPE}）的<b>入站解包</b>（帧压缩 S1，2026-12-09）。
 *
 * <p>
 * 线格式（帧体，即"长度前缀之后"的那段）：
 * <pre>
 *   [1字节内层类型][4字节解压后长度][Deflate 压缩数据]
 * </pre>
 * 详见 {@code game-platform/engine/docs/07-frame-compression.md} 第三节。
 *
 * <h2>为什么只做解包，不做打包</h2>
 * 出站压缩要客户端先支持；而"响应跟随请求"让服务端可以先上线（见设计稿第七节）：
 * 客户端不发 103 时，本类<b>一次都不会被调用</b>，线上字节与改造前逐字节一致。
 *
 * <h2>安全边界（每一条都对应一条用例）</h2>
 * <ul>
 *   <li><b>单层</b>：内层类型仍是 103 一律拒绝 —— 否则"压缩套压缩"能指数级放大解压开销；</li>
 *   <li><b>解压上限</b>：声明长度超过 {@code maxPlainBytes} 直接拒绝，<b>在分配与解压之前</b>判；
 *       这是防"解压炸弹"的唯一防线（几 KB 的 Deflate 可以解出 GB 级数据）；</li>
 *   <li><b>声明必须诚实</b>：解到声明长度却没结束（说明真实数据更多）、或没满就结束（说明更少）
 *       都拒绝 —— 否则"声明值"会变成一个不受约束的分配提示；</li>
 *   <li><b>绝不回退成明文解析</b>：格式错就丢这一帧，不把压缩数据当业务消息解析。</li>
 * </ul>
 *
 * <p>
 * <b>拒绝的后果是"丢帧 + 计数器 + WARN"，不是关会话</b>：压缩帧格式错说明对端实现有问题，
 * 关会话会把"客户端一个小 bug"放大成"玩家掉线"。需要严格模式时由端点配置决定（S3）。
 *
 * <h2>并发与 native 生命周期（P1-1，2026-12-26）</h2>
 * {@link Inflater} 是 native 对象，按 IO 线程缓存在 {@link ThreadLocal} 里并用 {@code reset()}
 * 复用；线程数与 EventLoop 数绑定、长期存活且不增长。引擎停机时由
 * {@link AbstractTransportEngine#_rollbackOnce()} 调用 {@link #releaseThreadLocal()} 对每个
 * EventLoop 线程执行 {@code end()}（通过 {@code eventLoop.execute(...)} 在线程自身上清理），
 * 避免 native 内存滞留。工作数组同样按线程复用、按需扩容。
 */
final class CompressedEnvelope {

    /** 帧体头部宽度：内层类型(1) + 解压后长度(4)。 */
    static final int HEADER_BYTES = 5;

    /**
     * 单个压缩帧允许解出的明文上限（1 MB）。
     * <p>
     * 取值理由：业务上行请求按设计应在几十 KB 量级；1 MB 已经比正常请求大一个数量级，
     * 同时保证最坏情况下的单帧分配可控（S1 用常量，S2 再加端点配置键）。
     */
    static final int DEFAULT_MAX_PLAIN_BYTES = 1024 * 1024;

    /** IO 线程私有的解压器与工作数组。 */
    private static final ThreadLocal<Inflater> INFLATER = ThreadLocal.withInitial(Inflater::new);
    private static final ThreadLocal<byte[]> SCRATCH = ThreadLocal.withInitial(() -> new byte[4096]);
    private static final ThreadLocal<byte[]> OUTPUT = ThreadLocal.withInitial(() -> new byte[4096]);

    private CompressedEnvelope() {
    }

    /**
     * 停机时清理当前 IO 线程持有的 native {@link Inflater}（不清理 ThreadLocalMap 本身，
     * 避免共享 EventLoop 被别的引擎关闭时误伤；end 后若还有调用会重新创建）。
     */
    static void releaseThreadLocal() {
        Inflater inflater = INFLATER.get();
        inflater.end();
        INFLATER.remove();
        SCRATCH.remove();
        OUTPUT.remove();
    }

    /** 解包结果：内层类型 + 已解压的消息体（<b>堆</b>缓冲，见 {@link MyByteBuffer#array()} 的前置条件）。 */
    static final class Decoded {
        private final byte type;
        private final MyByteBuffer body;
        private final int plainBytes;

        private Decoded(byte type, MyByteBuffer body, int plainBytes) {
            this.type = type;
            this.body = body;
            this.plainBytes = plainBytes;
        }

        byte type() {
            return type;
        }

        /** 消息体缓冲，读指针在 0：调用方按 {@code body.get()} 取内层类型之后的载荷。 */
        MyByteBuffer body() {
            return body;
        }

        int plainBytes() {
            return plainBytes;
        }
    }

    /**
     * 只读地取出"解压后长度"（<b>不推进读指针、不解压</b>）。
     *
     * <p>
     * <b>为什么需要它</b>：解压预算必须在<b>花掉 CPU 之前</b>扣，否则"先解 1 MB 再判断该不该解"
     * 等于没有预算。5 字节头部读出来就能知道声明长度。
     *
     * @param envelopeBody 帧体（读指针已越过类型字节 103）
     * @return 声明长度；<b>{@code -1} = 头部不足或内层类型非法</b>（调用方按拒绝处理）
     */
    static int peekDeclaredLength(MyByteBuffer envelopeBody) {
        if (envelopeBody.readableBytes() < HEADER_BYTES) {
            return -1;
        }
        byte[] header = envelopeBody.getByteArray(HEADER_BYTES);
        if (header[0] == MessageTypes.COMPRESSED_ENVELOPE) {
            return -1;
        }
        return ((header[1] & 0xFF) << 24) | ((header[2] & 0xFF) << 16)
                | ((header[3] & 0xFF) << 8) | (header[4] & 0xFF);
    }

    /**
     * 拆开一个压缩帧。
     *
     * @param envelopeBody  帧体（读指针已越过"1 字节类型 103"）
     * @param maxPlainBytes 明文上限（{@code <= 0} 时用 {@link #DEFAULT_MAX_PLAIN_BYTES}）
     * @return 解包结果；<b>{@code null} 表示这一帧被拒</b>（原因已由调用方计数/告警）
     */
    static Decoded unwrap(MyByteBuffer envelopeBody, int maxPlainBytes) {
        int limit = maxPlainBytes <= 0 ? DEFAULT_MAX_PLAIN_BYTES : maxPlainBytes;
        if (envelopeBody.readableBytes() < HEADER_BYTES) {
            return null;
        }
        byte innerType = envelopeBody.get();
        if (innerType == MessageTypes.COMPRESSED_ENVELOPE) {
            return null;
        }
        int declared = envelopeBody.getInt();
        if (declared < 0 || declared > limit) {
            return null;
        }
        byte[] compressed = envelopeBody.getByteArray(envelopeBody.readableBytes());
        byte[] plain = inflate(compressed, declared);
        if (plain == null) {
            return null;
        }
        return new Decoded(innerType, new MyByteBuffer(plain), declared);
    }

    /**
     * 把 Deflate 数据解成<b>恰好</b> {@code declared} 字节。
     *
     * @return 解出的明文；{@code null} = 截断 / 损坏 / 与声明长度不符
     */
    private static byte[] inflate(byte[] compressed, int declared) {
        Inflater inflater = INFLATER.get();
        byte[] out = declared <= OUTPUT.get().length ? OUTPUT.get() : growOutput(declared);
        try {
            inflater.reset();
            inflater.setInput(compressed);
            if (declared == 0) {
                // 空明文也是合法的（例如只有头部的握手帧）：解出 0 字节且流已结束才算对。
                byte[] probe = SCRATCH.get();
                return inflater.inflate(probe, 0, 1) == 0 && inflater.finished() ? EMPTY : null;
            }
            int off = 0;
            while (true) {
                int n = inflater.inflate(out, off, declared - off);
                off += n;
                if (inflater.finished()) {
                    // 解完了：必须正好装满声明长度，多了少了都说明"声明不诚实"
                    return off == declared ? java.util.Arrays.copyOf(out, declared) : null;
                }
                if (n == 0) {
                    // 没有进展却还没结束：输入被截断，或需要字典（本工程不使用预设字典）
                    return null;
                }
                if (off == declared) {
                    // 装满但流没结束：真实数据比声明更多（继续解会越界）
                    return null;
                }
            }
        } catch (DataFormatException e) {
            return null;
        } finally {
            // 必须清空输入引用，否则 ThreadLocal 会钉住上一帧的 compressed 数组直到下一次 resize。
            inflater.reset();
        }
    }

    private static final byte[] EMPTY = new byte[0];

    private static byte[] growOutput(int declared) {
        byte[] out = new byte[Math.max(declared, OUTPUT.get().length * 2)];
        OUTPUT.set(out);
        return out;
    }
}
