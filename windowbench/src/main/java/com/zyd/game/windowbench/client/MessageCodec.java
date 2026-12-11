package com.zyd.game.windowbench.client;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 游戏服消息层的编解码（<b>与载体无关</b>）。
 * <p>
 * 这一层是压测端唯一"每个字节都要对"的地方，因此：
 * <ul>
 *   <li><b>零依赖</b>：只用 JDK 的字节操作，不引用 Netty / engine / protobuf。
 *       这样它既能脱离网络单测，也不会把载体或某个库绑进来；</li>
 *   <li>载体只负责搬运字节：WebSocket 的 {@code BinaryWebSocketFrame}、将来的裸 TCP 流，
 *       区别只在"怎么运"，帧格式完全一致。</li>
 * </ul>
 *
 * <h2>帧格式（字节布局，业务默认的<b>无序号</b>帧）</h2>
 * <pre>
 * ┌────────────────┬──────────┬──────────┬──────────┬──────────────┐
 * │ int32 length   │ byte     │ byte     │ bytes    │ bytes        │
 * │ 4 字节，大端    │ msgType  │ cmdLen   │ cmd      │ payload      │
 * │ = 其后总字节数   │ 见下      │ 固定 1    │ ASCII    │ PB 序列化字节 │
 * └────────────────┴──────────┴──────────┴──────────┴──────────────┘
 * length = 1(msgType) + 1(cmdLen) + cmd.length + payload.length
 * </pre>
 *
 * <h2>这些数字的来源（不是猜的）</h2>
 * <ul>
 *   <li>4 字节长度前缀 + 1 字节类型：{@code engine-api} 的 {@code SimpleWebSocketClient}
 *       源码与 {@code engine-main} 的 {@code TcpInboundHandler} 一致；</li>
 *   <li>cmd 长度前缀 1 字节：{@code ConfigConst.CMD_PB_MESSAGE_CMD_STRING_PREFIX_LENGTH = 1}
 *       （javap 核对）；</li>
 *   <li>{@code msgType = 2}：旧代 {@code EXTENSION_PROTOBUF_WITHOUT_SEQ} 与新代
 *       {@code EXTENSION_WITHOUT_SEQ} <b>取值都是 2</b>，因此与协议代际无关；
 *       gameclient 的 {@code CmdPbRequest}/{@code CmdJsonRequest} 也都返回 2。</li>
 * </ul>
 *
 * <h2>两种线格式（帧格式轴）</h2>
 * 与 engine 的 {@code CmdWireMode} 一一对应，由 {@code msgType} 决定用哪一种：
 * <pre>
 * WITHOUT_SEQ（msgType=2，业务默认）：
 *   [int32 length][byte 2][byte cmdLen][cmd][payload]
 *   length = 1 + 1 + cmd.length + payload.length
 *
 * WITH_SEQ（msgType=4）：
 *   [int32 length][byte 4][int32 seq][byte cmdLen][cmd][payload]
 *   length = 1 + 4 + 1 + cmd.length + payload.length
 * </pre>
 * 载荷格式（Protobuf / JSON）是<b>另一条正交的轴</b>，但本层不受它影响：两种格式下
 * cmd 前缀宽度都是 1（engine 的 {@code CMD_PB_…} 与 {@code CMD_JSON_…} 两个常量当前取值相同），
 * 而载荷在本层是<b>不透明字节</b> —— 所以"发 JSON"只是调用方把 JSON 字节当 payload 传进来，
 * 本类不需要任何改动。
 *
 * <h2>这些数字的来源（不是猜的）</h2>
 * <ul>
 *   <li>4 字节长度前缀 + 1 字节类型：{@code engine-api} 的 {@code SimpleWebSocketClient}
 *       源码与 {@code engine-main} 的 {@code TcpInboundHandler} 一致；</li>
 *   <li>cmd 长度前缀 1 字节：{@code ConfigConst.CMD_PB_MESSAGE_CMD_STRING_PREFIX_LENGTH = 1}
 *       （javap 核对）；</li>
 *   <li>序号字段 4 字节：{@code ConfigConst.CMD_PB_MESSAGE_SEQ_FIELD_LENGTH = 4}
 *       （同上的两个常量）；</li>
 *   <li>{@code msgType = 2}：旧代 {@code EXTENSION_PROTOBUF_WITHOUT_SEQ} 与新代
 *       {@code EXTENSION_WITHOUT_SEQ} <b>取值都是 2</b>，因此与协议代际无关；
 *       gameclient 的 {@code CmdPbRequest}/{@code CmdJsonRequest} 也都返回 2。</li>
 * </ul>
 *
 * <h2>序号（WITH_SEQ）用不用</h2>
 * 登录响应带 {@code rqstMsgSeed}（上行消息序号种子），说明协议支持带序号的消息
 * （{@link #TYPE_EXTENSION_WITH_SEQ} = 4）。但 <b>gameclient 的所有请求都走无序号(2)</b>，
 * 服务端对无序号消息也不做序号校验。压测端因此默认也用 2 —— 少一个必须与服务器状态同步的变量，
 * 这正是压测想要的（否则虚拟玩家断线重连后序号对不上会被拒）。
 * <p>
 * 带序号的帧本类<b>也实现</b>（{@link #encode(byte, int, String, byte[])} 与
 * {@link Decoder}），并由 {@code EngineWireCompatibilityTest} 与 engine 真实的
 * {@code CmdPbWithSeqMessageCreator} 对过字节 —— 这样"服务端哪天强制序号"不必改协议层代码，
 * 只需把调用处的 {@code msgType} 换成 4 并给出序号。
 */
public final class MessageCodec {

    /**
     * 长度前缀占的字节数。
     */
    public static final int LENGTH_FIELD_BYTES = 4;
    /**
     * cmd 的长度前缀占的字节数（1 表示 cmd 最长 255 字节）。
     */
    public static final int CMD_LENGTH_FIELD_BYTES = 1;
    /**
     * 序号字段占的字节数（<b>只有</b>带序号的帧才有这一段）。
     * <p>
     * 取值与 engine 的 {@code ConfigConst.CMD_PB_MESSAGE_SEQ_FIELD_LENGTH} /
     * {@code CMD_JSON_MESSAGE_SEQ_FIELD_LENGTH} 一致（两个常量分开定义，但当前都是 4）。
     */
    public static final int SEQ_FIELD_BYTES = 4;
    /**
     * 单个消息包的上限，与服务端 {@code MAX_IN_BYTE_NUM} 一致。
     * <p>
     * 刻意保持一致：服务端收到超限包会直接抛错断连；压测端在发送侧就拦住，
     * 问题会以"我构造的消息太大"暴露，而不是"连着连着就断了"这种难查的现象。
     */
    public static final int MAX_PACKET_BYTES = 65536;

    /**
     * 扩展消息，不带序号（所有业务消息用这个）。
     */
    public static final byte TYPE_EXTENSION_WITHOUT_SEQ = 2;
    /**
     * 心跳。
     */
    public static final byte TYPE_PING_PONG = 3;
    /**
     * 扩展消息，带序号（帧里多 4 字节序号，见 {@link #encode(byte, int, String, byte[])}）。
     */
    public static final byte TYPE_EXTENSION_WITH_SEQ = 4;
    /**
     * 压缩外层（帧压缩，与服务端 {@code MessageTypes.COMPRESSED_ENVELOPE} 同值）。
     * <p>
     * 帧体 = {@code [1字节内层类型][4字节解压后长度][Deflate 数据]}；内层数据是
     * "原本跟在类型字节之后的那些字节"（{@code [seq?][cmdLen][cmd][payload]}）。
     * 完整规则见 {@code game-platform/engine/docs/07-frame-compression.md}。
     * <p>
     * <b>只允许一层</b>：内层类型不能又是 103（服务端会拒）。
     */
    public static final byte TYPE_COMPRESSED_ENVELOPE = 103;

    /**
     * 解压帧允许的最大明文（1 MB，与服务端 {@code CompressedEnvelope.DEFAULT_MAX_PLAIN_BYTES} 一致）。
     * <p>
     * 两端必须同值：本站用在压测端上拒绝"超过上限"的压缩帧——如果放宽，
     * 就会测出"服务端丢帧、压测端却以为正常"的假通过。
     */
    public static final int MAX_DECOMPRESSED_BYTES = 1024 * 1024;

    /** 压缩外层的头部字节数：1 内层类型 + 4 解压后长度。 */
    public static final int COMPRESSED_HEADER_BYTES = 5;

    private MessageCodec() {
    }

    /**
     * 一条已解析的消息。
     *
     * @param msgType 消息类型（见本类常量）
     * @param seq     序号；不带序号的帧恒为 0
     * @param cmd     命令号，例如 {@code 0_0}；心跳等无 cmd 的消息为空串
     * @param payload 载荷（Protobuf 序列化字节，或 JSON 文本字节）
     */
    public record Frame(byte msgType, int seq, String cmd, byte[] payload) {

        /**
         * 不带序号的帧（{@code msgType=2}，业务默认）的便捷构造：{@code seq} 恒为 0。
         * <p>
         * 保留这个重载是为了让"绝大多数的无序号帧"在调用处不必写那个 0 ——
         * 但带序号的帧必须显式给 seq，否则会把序号丢掉。
         */
        public Frame(byte msgType, String cmd, byte[] payload) {
            this(msgType, 0, cmd, payload);
        }

        /**
         * 载荷长度（排障时最常看的值）。
         */
        public int payloadLength() {
            return payload == null ? 0 : payload.length;
        }

        @Override
        public String toString() {
            return "Frame{msgType=" + msgType + (seq == 0 ? "" : ", seq=" + seq)
                    + ", cmd=" + cmd + ", payloadLen=" + payloadLength() + '}';
        }
    }

    /**
     * 一帧的拆包结果：<b>内层类型</b> + 类型字节之后的 body（压缩帧已经解开）。
     *
     * @param msgType 内层消息类型（明文帧就是它自己的类型）
     * @param body    {@code [seq?][cmdLen][cmd][payload]}（压缩帧是解压后的明文）
     */
    public record Unwrapped(byte msgType, byte[] body) {
    }

    /**
     * 拆一帧（压缩帧自动解开），返回内层类型与 body。
     *
     * <p>
     * <b>与 {@link Decoder} 是同一份规则</b>（只允许一层、声明长度必须相等、上限 1 MB）：
     * 压测主循环自己按长度前缀切帧（见 {@code RunOwnEngineBaseline.parseBody}），
     * 不走 {@code Decoder} —— 若两处各写一份解包，任一边放宽边界都会让"服务端偶发丢帧"
     * 在压测端表现成"数字偏低"而不是报错。
     *
     * @param data   承载这一帧的字节
     * @param offset 类型字节的位置（{@link #LENGTH_FIELD_BYTES}）
     * @param total  这一帧的结束下标（不含）
     * @return 内层类型与 body
     * @throws IllegalStateException 压缩帧不合法（流已错位，必须断连重连）
     */
    public static Unwrapped unwrap(byte[] data, int offset, int total) {
        if (offset < 0 || total <= offset || total > data.length) {
            throw new IllegalArgumentException("拆帧区间非法：offset=" + offset + "，total=" + total
                    + "，data=" + data.length);
        }
        byte msgType = data[offset];
        if (msgType != TYPE_COMPRESSED_ENVELOPE) {
            byte[] body = new byte[total - offset - 1];
            System.arraycopy(data, offset + 1, body, 0, body.length);
            return new Unwrapped(msgType, body);
        }
        return Decoder.unwrapCompressed(data, offset + 1, total);
    }

    /**
     * 编码一帧：{@code [int length][byte msgType][byte cmdLen][cmd][payload]}。
     *
     * @param msgType 消息类型
     * @param cmd     命令号；心跳等无 cmd 的场景传空串或 null
     * @param payload 载荷；null 视为空
     * @throws IllegalArgumentException cmd 超长或包体超过 {@link #MAX_PACKET_BYTES}
     */
    public static byte[] encode(byte msgType, String cmd, byte[] payload) {
        return encode(msgType, 0, cmd, payload);
    }

    /**
     * 编码一帧，并显式给出<b>序号</b>：{@code [int length][byte msgType][int32 seq][byte cmdLen][cmd][payload]}。
     * <p>
     * <b>序号写不写由 {@code msgType} 决定</b>（{@link #TYPE_EXTENSION_WITH_SEQ} 才写），
     * 与 engine 的 {@code CmdWireMode} 一致：帧里有没有序号是"消息类型"的属性，
     * 不是一个可以自由勾选的开关。所以传了非 0 的 {@code seq} 而 {@code msgType} 又不是 4 时，
     * 这里<b>直接报错</b>而不是静默忽略 —— 静默忽略会造出"类型说无序号、你以为有序号"的帧，
     * 症状是"序号对不上但没人报错"，比抛异常难查得多。
     *
     * @param msgType 消息类型；只有 {@link #TYPE_EXTENSION_WITH_SEQ} 会写出序号字段
     * @param seq     序号；{@code msgType != 4} 时必须为 0
     * @param cmd     命令号；心跳等无 cmd 的场景传空串或 null
     * @param payload 载荷；null 视为空
     * @throws IllegalArgumentException {@code msgType != 4} 却给了非 0 序号、cmd 超长、或包体超上限
     */
    public static byte[] encode(byte msgType, int seq, String cmd, byte[] payload) {
        byte[] cmdBytes = cmd == null ? new byte[0] : cmd.getBytes(StandardCharsets.US_ASCII);
        byte[] body = payload == null ? new byte[0] : payload;
        if (cmdBytes.length > 255) {
            throw new IllegalArgumentException("cmd 超过 255 字节上限: " + cmd);
        }
        boolean withSeq = msgType == TYPE_EXTENSION_WITH_SEQ;
        if (!withSeq && seq != 0) {
            throw new IllegalArgumentException("msgType=" + msgType + " 的帧不带序号，seq 必须为 0（收到 seq=" + seq
                    + "）。要用序号请把 msgType 换成 " + TYPE_EXTENSION_WITH_SEQ + "。");
        }
        int seqBytes = withSeq ? SEQ_FIELD_BYTES : 0;
        int length = 1 + seqBytes + CMD_LENGTH_FIELD_BYTES + cmdBytes.length + body.length;
        if (length > MAX_PACKET_BYTES) {
            throw new IllegalArgumentException("消息包超过上限: length=" + length + " > " + MAX_PACKET_BYTES
                    + "（cmd=" + cmd + ", payload=" + body.length + "）");
        }
        byte[] out = new byte[LENGTH_FIELD_BYTES + length];
        writeInt(out, 0, length);
        int at = LENGTH_FIELD_BYTES;
        out[at++] = msgType;
        if (withSeq) {
            writeInt(out, at, seq);
            at += SEQ_FIELD_BYTES;
        }
        out[at++] = (byte) cmdBytes.length;
        System.arraycopy(cmdBytes, 0, out, at, cmdBytes.length);
        at += cmdBytes.length;
        System.arraycopy(body, 0, out, at, body.length);
        return out;
    }

    /**
     * 这一帧在线上占多少字节，<b>不真的编码</b>。
     * <p>
     * 压测要统计"上行/下行字节数"，如果在统计时再编码一遍，就等于给每次请求多加一次数组分配 ——
     * 这个开销会进入被测路径，直接压低测出来的吞吐。所以字节数是按格式算出来的，
     * 并且与 {@link #encode} 用的是同一套公式（有专门的用例把两者钉在一起）。
     */
    public static int frameSize(String cmd, int payloadLength) {
        return frameSize(TYPE_EXTENSION_WITHOUT_SEQ, cmd, payloadLength);
    }

    /**
     * 这一帧在线上占多少字节（按 {@code msgType} 判定是否含序号字段），<b>不真的编码</b>。
     *
     * @param msgType       消息类型；{@link #TYPE_EXTENSION_WITH_SEQ} 时计入序号字段
     * @param cmd           命令号
     * @param payloadLength 载荷字节数
     */
    public static int frameSize(byte msgType, String cmd, int payloadLength) {
        int cmdLength = cmd == null ? 0 : cmd.length();
        int seqBytes = msgType == TYPE_EXTENSION_WITH_SEQ ? SEQ_FIELD_BYTES : 0;
        return LENGTH_FIELD_BYTES + 1 + seqBytes + CMD_LENGTH_FIELD_BYTES + cmdLength
                + Math.max(0, payloadLength);
    }

    /**
     * 编码一帧，<b>必要时压成压缩外层</b>（帧压缩 S2，2026-12-09）。
     *
     * <p>
     * <b>默认不压缩</b>：{@code minBodyBytes <= 0} 时行为与 {@link #encode(byte, int, String, byte[])}
     * <b>逐字节一致</b>（压测的 base 线必须是这样，否则历史数据不可比）。
     *
     * <p>
     * 压不压不是"看配置"就完事，还要看<b>压完是否真的更小</b>：压缩外层多 5 字节头
     * （1 内层类型 + 4 解压后长度），所以判据是 {@code compressed.length + 5 < innerBody.length}。
     * 用 {@code compressed.length < innerBody.length} 会出现"压完更大还照发"。
     *
     * @param msgType      内层消息类型（2 / 4 / 3 …）
     * @param seq          序号（只有 {@link #TYPE_EXTENSION_WITH_SEQ} 允许非 0）
     * @param cmd          命令号
     * @param payload      载荷
     * @param minBodyBytes 内层体达到多少字节才考虑压缩；{@code <= 0} = 关闭压缩
     * @return 一帧字节（可能已压缩）
     */
    public static byte[] encodeMaybeCompressed(byte msgType, int seq, String cmd, byte[] payload,
            int minBodyBytes) {
        return maybeCompress(encode(msgType, seq, cmd, payload), minBodyBytes);
    }

    /**
     * 把一条<b>已编码的明文帧</b>按需压成压缩外层（帧压缩 S2）。
     *
     * <p>
     * <b>为什么单独有这个入口</b>：压测主循环里有一类帧不经过 {@link #encode(byte, int, String, byte[])}
     * （心跳帧的载荷直接跟在类型字节后面，没有 {@code [cmdLen][cmd]} 那一段，见
     * {@code RunOwnEngineBaseline.LoadMode#encodeFrame}）。它们同样要能压，而"压缩规则"只能有一份 ——
     * 两处各写一遍就会出现"一边记得 +5 头、另一边忘了"的不对称。
     *
     * <p>
     * {@code minBodyBytes <= 0} 时<b>原样返回</b>（同一个数组，逐字节一致），
     * 这是压测 base 线必须保持的行为。
     *
     * @param plainFrame   已编码的明文帧（{@code [int32 length][byte type][...]}）
     * @param minBodyBytes 内层体达到多少字节才考虑压缩；{@code <= 0} = 关闭压缩
     * @return 一帧字节（可能已压缩；关闭或压不动时是 {@code plainFrame} 本身）
     * @throws IllegalArgumentException 传入的不是一条明文帧（太短，或已经是 103）
     */
    public static byte[] maybeCompress(byte[] plainFrame, int minBodyBytes) {
        if (minBodyBytes <= 0) {
            return plainFrame;
        }
        if (plainFrame.length < LENGTH_FIELD_BYTES + 1) {
            throw new IllegalArgumentException("明文帧至少要 " + (LENGTH_FIELD_BYTES + 1)
                    + " 字节（4 长度前缀 + 1 类型），收到 " + plainFrame.length + " 字节");
        }
        if (plainFrame[LENGTH_FIELD_BYTES] == TYPE_COMPRESSED_ENVELOPE) {
            throw new IllegalArgumentException("已经是压缩帧（type=" + TYPE_COMPRESSED_ENVELOPE
                    + "），不能二次压缩：压缩外层只允许一层（服务端会拒）");
        }
        // 内层体 = 类型字节之后的部分
        int innerOffset = LENGTH_FIELD_BYTES + 1;
        int innerLength = plainFrame.length - innerOffset;
        if (innerLength < minBodyBytes) {
            return plainFrame;
        }
        byte[] inner = new byte[innerLength];
        System.arraycopy(plainFrame, innerOffset, inner, 0, innerLength);
        byte[] compressed = deflate(inner);
        if (!worthCompressing(compressed.length, innerLength)) {
            return plainFrame;
        }
        int length = 1 + 1 + 4 + compressed.length;
        byte[] out = new byte[LENGTH_FIELD_BYTES + length];
        writeInt(out, 0, length);
        int at = LENGTH_FIELD_BYTES;
        out[at++] = TYPE_COMPRESSED_ENVELOPE;
        out[at++] = plainFrame[LENGTH_FIELD_BYTES];
        writeInt(out, at, innerLength);
        at += 4;
        System.arraycopy(compressed, 0, out, at, compressed.length);
        return out;
    }

    /**
     * 压完是否值得发压缩帧（<b>纯函数</b>，边界可直接单测）。
     *
     * <p>
     * 判据必须是 {@code compressedLen + HEADER < innerLen}，不是 {@code compressedLen < innerLen} ——
     * 压缩外层多 5 字节头（1 内层类型 + 4 解压后长度），漏掉它就会出现"压了反而更大还照发"。
     * 取"相等也不压"（{@code >=} 即回落）：字节数一样时发原帧更省 CPU，也让老客户端少一次解压。
     *
     * @param compressedLen Deflate 之后的字节数
     * @param innerLen      内层体字节数（类型字节之后的部分）
     */
    static boolean worthCompressing(int compressedLen, int innerLen) {
        return compressedLen + COMPRESSED_HEADER_BYTES < innerLen;
    }

    /**
     * 一帧（可能是压缩外层）在线上占多少字节。
     * <p>
     * 与 {@link #frameSize(byte, String, int)} 同一口径：<b>不真的编码</b>，
     * 因为压测统计字节数时再编码一次会把分配开销带进被测路径。
     * 压缩帧的压缩后长度仍然必须实测（Deflate 的压缩率取决于内容），所以这里只回答
     * "明文帧多少字节"，压缩帧请用 {@code encodeMaybeCompressed(...).length}。
     */
    public static int wireSize(byte[] encodedFrame) {
        return encodedFrame.length;
    }

    /** 标准 Deflate（与服务端 {@code CompressedEnvelope} 同一算法与默认参数）。 */
    static byte[] deflate(byte[] plain) {
        java.util.zip.Deflater deflater = new java.util.zip.Deflater();
        try {
            deflater.setInput(plain);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(32, plain.length / 2));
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

    /**
     * 流式帧解码器：把收到的字节喂进来，逐条取出完整消息。
     * <p>
     * 必须是流式的，因为载体不保证边界：
     * <ul>
     *   <li><b>粘包</b>：一个载体报文里可能有多条消息，必须按 {@code length} 循环拆；</li>
     *   <li><b>半包</b>：一条消息也可能跨两个载体报文，必须缓存等后续字节。</li>
     * </ul>
     * 服务端自带的 {@code SimpleWebSocketClient} 两者都没处理（它只读一次长度和类型，
     * 把剩下全部当一条消息），这正是压测端不能直接用它、必须自己实现这一层的原因。
     * <p>
     * 非线程安全：每个连接一个实例，只在 I/O 线程里使用。
     */
    public static final class Decoder {
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(1024);

        /**
         * 追加收到的字节。
         */
        public void append(byte[] bytes, int offset, int length) {
            buffer.write(bytes, offset, length);
        }

        /**
         * 取出下一条完整消息；数据不足时返回 null（等更多字节）。
         *
         * <p>
         * <b>支持压缩外层（103）</b>：遇到压缩帧先解包，再按<b>内层类型</b>解析，
         * 返回的 {@link Frame#msgType()} 是内层类型（调用方不需要知道它被压过）。
         * 解包规则与服务端一致：只允许一层、解压后长度必须等于声明值、上限 1 MB。
         *
         * @throws IllegalStateException 长度或 cmd 长度非法、或压缩帧不合法（流已错位，必须断连重连）
         */
        public Frame next() {
            byte[] data = buffer.toByteArray();
            if (data.length < LENGTH_FIELD_BYTES + 2) {
                return null;
            }
            int length = readInt(data, 0);
            if (length <= 0 || length > MAX_PACKET_BYTES) {
                throw new IllegalStateException("非法长度字段: " + length
                        + "（流已错位，应断连重连；当前缓存 " + data.length + " 字节）");
            }
            int total = LENGTH_FIELD_BYTES + length;
            if (data.length < total) {
                return null;
            }
            Unwrapped unwrapped = unwrap(data, LENGTH_FIELD_BYTES, total);
            byte msgType = unwrapped.msgType();
            byte[] body = unwrapped.body();

            // 消费掉本条：剩余字节保留给下一次解析（粘包就靠这里循环取完）。
            byte[] rest = new byte[data.length - total];
            System.arraycopy(data, total, rest, 0, rest.length);
            buffer.reset();
            buffer.write(rest, 0, rest.length);
            return parseBody(msgType, body);
        }

        /**
         * 拆开压缩外层，返回内层类型与内层体。
         * <p>
         * <b>为什么这些校验要与服务端逐条对齐</b>：本站是"两端实现"，任何一边放宽边界，
         * 另一边就会在被压测时表现成"偶发丢帧"。这里的每条 throw 都对应服务端的一条拒绝规则。
         */
        private static Unwrapped unwrapCompressed(byte[] data, int offset, int total) {
            if (total - offset < 5) {
                throw new IllegalStateException("压缩帧体不足 5 字节头（length=" + (total - LENGTH_FIELD_BYTES) + "）");
            }
            byte innerType = data[offset];
            if (innerType == TYPE_COMPRESSED_ENVELOPE) {
                throw new IllegalStateException("压缩帧内层类型不能又是 103（只允许一层）");
            }
            int declared = readInt(data, offset + 1);
            if (declared < 0 || declared > MAX_DECOMPRESSED_BYTES) {
                throw new IllegalStateException("压缩帧声明长度非法: " + declared
                        + "（上限 " + MAX_DECOMPRESSED_BYTES + "）");
            }
            int start = offset + 5;
            byte[] plain;
            java.util.zip.Inflater inflater = new java.util.zip.Inflater();
            try {
                inflater.setInput(data, start, total - start);
                plain = new byte[declared];
                int off = 0;
                while (true) {
                    int n = inflater.inflate(plain, off, declared - off);
                    off += n;
                    if (inflater.finished()) {
                        if (off != declared) {
                            throw new IllegalStateException("压缩帧实际解出 " + off + " 字节，与声明的 "
                                    + declared + " 不符");
                        }
                        break;
                    }
                    if (n == 0 || off == declared) {
                        throw new IllegalStateException("压缩帧数据不完整（已解 " + off + "/" + declared + "）");
                    }
                }
            } catch (java.util.zip.DataFormatException e) {
                throw new IllegalStateException("压缩帧 Deflate 数据非法", e);
            } finally {
                inflater.end();
            }
            return new Unwrapped(innerType, plain);
        }

        /**
         * 把"类型之后的那段字节"解析成 {@link Frame}。
         * <p>
         * 序号写不写由消息类型决定，与 encode 侧同一判据（见 {@link #TYPE_EXTENSION_WITH_SEQ}）。
         */
        private static Frame parseBody(byte msgType, byte[] body) {
            int cursor = 0;
            int seq = 0;
            if (msgType == TYPE_EXTENSION_WITH_SEQ) {
                if (body.length < SEQ_FIELD_BYTES + CMD_LENGTH_FIELD_BYTES) {
                    throw new IllegalStateException("带序号的帧长度不足: body=" + body.length
                            + "（至少需要 " + (SEQ_FIELD_BYTES + CMD_LENGTH_FIELD_BYTES) + " 字节）");
                }
                seq = readInt(body, cursor);
                cursor += SEQ_FIELD_BYTES;
            }
            if (body.length < cursor + 1) {
                throw new IllegalStateException("帧体缺少 cmd 长度字段: body=" + body.length);
            }
            int cmdLen = body[cursor] & 0xFF;
            if (cursor + 1 + cmdLen > body.length) {
                throw new IllegalStateException(
                        "非法 cmd 长度: " + cmdLen + "（body=" + body.length + "，流已错位）");
            }
            String cmd = new String(body, cursor + 1, cmdLen, StandardCharsets.US_ASCII);
            int payloadStart = cursor + 1 + cmdLen;
            int payloadLength = body.length - payloadStart;
            byte[] payload = new byte[payloadLength];
            System.arraycopy(body, payloadStart, payload, 0, payloadLength);
            return new Frame(msgType, seq, cmd, payload);
        }

        /**
         * 当前缓存里还剩多少字节。
         * <p>
         * 排障用：断连前若这个值一直不为 0，说明对端发了一半或协议不符。
         */
        public int bufferedBytes() {
            return buffer.size();
        }

        /**
         * 清空缓存（断连重连时调用，避免把上一个连接的残字节当成新消息）。
         */
        public void reset() {
            buffer.reset();
        }
    }

    /**
     * 编码若干帧并拼成一段连续字节（用于构造"一次报文里有多条消息"的粘包场景）。
     */
    public static byte[] encodeAll(List<Frame> frames) {
        List<byte[]> parts = new ArrayList<>(frames.size());
        int total = 0;
        for (Frame frame : frames) {
            byte[] one = encode(frame.msgType(), frame.seq(), frame.cmd(), frame.payload());
            parts.add(one);
            total += one.length;
        }
        byte[] out = new byte[total];
        int at = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, out, at, part.length);
            at += part.length;
        }
        return out;
    }

    private static void writeInt(byte[] target, int offset, int value) {
        target[offset] = (byte) (value >>> 24);
        target[offset + 1] = (byte) (value >>> 16);
        target[offset + 2] = (byte) (value >>> 8);
        target[offset + 3] = (byte) value;
    }

    private static int readInt(byte[] source, int offset) {
        return ((source[offset] & 0xFF) << 24)
                | ((source[offset + 1] & 0xFF) << 16)
                | ((source[offset + 2] & 0xFF) << 8)
                | (source[offset + 3] & 0xFF);
    }
}