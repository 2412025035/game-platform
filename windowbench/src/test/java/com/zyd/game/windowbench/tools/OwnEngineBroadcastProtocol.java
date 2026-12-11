package com.zyd.game.windowbench.tools;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 自有引擎基准用的<b>广播（帧同步 / 状态同步）</b>协议测试样例：订阅、服务端推帧、补帧请求。
 *
 * <h2>为什么需要这一套（用户 2026-10-19 拍板的方向）</h2>
 * 现有两种模式（{@code pingpong} / {@code lane}）都是"<b>一请求一响应、串行等</b>"，
 * 而 UDP 的真实用途是<b>帧同步</b>与<b>状态同步</b>：客户端<b>不等响应</b>，
 * 服务端<b>按固定帧率广播</b>。两种负载的差别是量级级的 ——
 * 实测 5% 丢包下串行往返崩塌 332 倍（{@code game-platform/windowbench/copilot-instructions.md} §十一·三），
 * 那不是 UDP 的代价，而是"串行等响应"这个模型的失真。
 *
 * <h2>两种语义共用一套帧，只在"客户端要不要补帧"上分道</h2>
 * <ul>
 *   <li><b>状态同步</b>（{@link Semantics#STATE}，<b>最新优先</b>）：丢了就丢了，
 *       下一帧的状态会覆盖它。客户端<b>只收</b>，不补帧。</li>
 *   <li><b>帧同步</b>（{@link Semantics#FRAME}，<b>可靠有序</b>）：客户端发现
 *       {@code seq} 有缺口就发 {@link #NACK_CMD}，服务端从<b>环形缓冲</b>里把缺的帧补发过来。
 *       这条路径测的是"在裸 UDP 上自己实现可靠有序"的代价（额外 RTT + 服务端缓冲），
 *       也正是 KCP 选型要回答的那个问题。</li>
 * </ul>
 * <b>两种语义用的是同一套消息</b>（同一个 {@link #FRAME_CMD}、同一个帧体）——
 * 差别只在客户端<b>是否发 NACK</b>。这样"两种语义的数字"才是同一个模型下的对比，
 * 而不是两套代码各自的数字。
 *
 * <h2>帧体的字段为什么是这三个</h2>
 * <ul>
 *   <li>{@link #FIELD_SEQ}：<b>判丢帧的唯一依据</b>。靠"等了多久没来"判丢帧会把
 *       "服务端卡了一下"也算成丢帧；靠序号缺口则与时间无关。</li>
 *   <li>{@link #FIELD_SENT_AT_NANOS}：服务端发出时刻（{@code System.nanoTime()}）。
 *       客户端算 {@code now - sentAt} 就是<b>这一帧的端到端延迟</b>。
 *       <b>前提</b>：两端时钟同源。同进程必然同源；同机两个进程在 Windows 上都走 QPC，
 *       实测可用；<b>跨机器不可比</b>（见 {@code RunOwnEngineBaseline} 的报告口径）。</li>
 *   <li>{@link #FIELD_FILLER}：把帧撑到 {@code --payload} 指定的字节数 ——
 *       载荷大小直接影响吞吐，不该只让串行模式可调。</li>
 * </ul>
 *
 * <h2>为什么自建而不是复用真实产物</h2>
 * 与 {@link OwnEngineLaneProtocol} / {@link OwnEngineClaimProtocol} 同一个理由：
 * 基准要自包含，而真实产物由不属于自有工程的模块产出。
 * cmd 用 {@code B_3}/{@code B_4}/{@code B_5}，与泳道测试样例 {@code B_1}、认领测试样例 {@code B_2} 并列，
 * 三者可以同时加载（不同包名、不同 {@code .ds} 文件）。
 */
public final class OwnEngineBroadcastProtocol {

    /**
     * 广播的两种语义。
     * <p>
     * <b>为什么放在协议层</b>：它决定"客户端要不要发 {@link #NACK_CMD}"，
     * 而"发不发"这件事是协议行为而不是压测参数 —— 放在这里，两处（客户端驱动与报告口径）
     * 引用的是同一个枚举，不会出现"报告说 frame、实际没补帧"这种不一致。
     */
    public enum Semantics {
        /** 状态同步：最新优先，丢帧由下一帧覆盖，客户端只收。 */
        STATE("state", "状态同步（最新优先，不补帧）"),
        /** 帧同步：可靠有序，缺帧就发 NACK 从服务端环形缓冲补发。 */
        FRAME("frame", "帧同步（可靠有序，缺帧补发）");

        public final String id;
        public final String description;

        Semantics(String id, String description) {
            this.id = id;
            this.description = description;
        }

        /**
         * @param raw 命令行取值
         * @return 对应语义
         * @throws IllegalArgumentException 未知取值（列出可选值，不静默回落 ——
         *         回落会让"想测帧同步"变成"其实在测状态同步"，而两种数字差一个量级）
         */
        public static Semantics of(String raw) {
            for (Semantics semantics : values()) {
                if (semantics.id.equals(raw)) {
                    return semantics;
                }
            }
            throw new IllegalArgumentException("--semantics 只支持 state 或 frame，收到：" + raw);
        }
    }

    /** 订阅：客户端告诉服务端"按这个帧率、这个载荷给我推帧"。 */
    public static final String SUBSCRIBE_CMD = "B_3";

    /**
     * 推帧：<b>服务端 → 客户端</b>方向（客户端永不发送它）。
     * <p>
     * 之所以仍然声明一个空的请求类（{@link #FRAME_REQUEST_CLASS}）：映射表里每个 cmd 都有
     * "请求类 + 响应类"两项，保持形状统一比"为推帧方向开特例"更不容易在加载期出问题。
     */
    public static final String FRAME_CMD = "B_4";

    /** 补帧请求：帧同步语义下客户端发现序号缺口时发它。 */
    public static final String NACK_CMD = "B_5";

    /** 测试样例的 protobuf 包名。 */
    public static final String PACKAGE = "bench.broadcast";

    public static final String SUBSCRIBE_REQUEST_CLASS = PACKAGE + ".BenchSubscribeRequest";
    public static final String SUBSCRIBE_ACK_CLASS = PACKAGE + ".BenchSubscribeAck";
    public static final String FRAME_REQUEST_CLASS = PACKAGE + ".BenchFrameRequest";
    public static final String FRAME_CLASS = PACKAGE + ".BenchFrame";
    public static final String NACK_REQUEST_CLASS = PACKAGE + ".BenchNackRequest";
    public static final String NACK_ACK_CLASS = PACKAGE + ".BenchNackAck";

    /** 订阅请求：目标帧率（Hz）。服务端按它起定时器 —— 客户端的期望与服务器的行为必须同一个来源。 */
    public static final String FIELD_FRAME_RATE_HZ = "frameRateHz";

    /** 订阅请求 / 帧体：目标载荷字节数（帧体里那个是"服务端实际填了多少"，用于诊断）。 */
    public static final String FIELD_PAYLOAD_BYTES = "payloadBytes";

    /** 订阅应答：服务端将要发出的第一帧序号（客户端据此判断"从哪一帧开始数"）。 */
    public static final String FIELD_FIRST_SEQ = "firstSeq";

    /** 帧体：单调递增的帧序号（从 1 开始）。判丢帧的唯一依据。 */
    public static final String FIELD_SEQ = "seq";

    /** 帧体：服务端发出时刻（{@code System.nanoTime()}）。 */
    public static final String FIELD_SENT_AT_NANOS = "sentAtNanos";

    /** 帧体：填充串（把帧撑到目标字节数）。 */
    public static final String FIELD_FILLER = "filler";

    /** 补帧请求：要补的第一帧 / 最后一帧（含两端）。 */
    public static final String FIELD_FROM_SEQ = "fromSeq";

    public static final String FIELD_TO_SEQ = "toSeq";

    /** 补帧应答：服务端实际补发了几帧（0 = 已经不在环形缓冲里了）。 */
    public static final String FIELD_REPLAYED = "replayed";

    /** 描述符集合文件名。 */
    public static final String DESCRIPTOR_SET_FILE = "broadcast_fixture.ds";

    /** 映射文件名。 */
    public static final String MAPPING_FILE = "broadcast_fixture_mapping.xml";

    private OwnEngineBroadcastProtocol() {
    }

    /**
     * 把测试样例写进目录（幂等：同名文件直接覆盖）。
     *
     * @param dir 目标目录；不存在时创建
     * @return 写好的描述符集合文件路径（给日志与断言用）
     */
    public static Path writeFixture(Path dir) throws IOException {
        Files.createDirectories(dir);
        Path descriptorSet = dir.resolve(DESCRIPTOR_SET_FILE);
        Files.write(descriptorSet, descriptorSetBytes());
        Files.write(dir.resolve(MAPPING_FILE), mappingXml().getBytes(StandardCharsets.UTF_8));
        return descriptorSet;
    }

    /** 描述符集合的字节（{@code .ds} 文件内容）。 */
    public static byte[] descriptorSetBytes() {
        DescriptorProto subscribeRequest = DescriptorProto.newBuilder()
                .setName("BenchSubscribeRequest")
                .addField(int32Field(FIELD_FRAME_RATE_HZ, 1))
                .addField(int32Field(FIELD_PAYLOAD_BYTES, 2))
                .build();
        DescriptorProto subscribeAck = DescriptorProto.newBuilder()
                .setName("BenchSubscribeAck")
                .addField(int64Field(FIELD_FIRST_SEQ, 1))
                .addField(int32Field(FIELD_FRAME_RATE_HZ, 2))
                .build();
        DescriptorProto frameRequest = DescriptorProto.newBuilder()
                .setName("BenchFrameRequest")
                .build();
        DescriptorProto frame = DescriptorProto.newBuilder()
                .setName("BenchFrame")
                .addField(int64Field(FIELD_SEQ, 1))
                .addField(int64Field(FIELD_SENT_AT_NANOS, 2))
                .addField(int32Field(FIELD_PAYLOAD_BYTES, 3))
                .addField(stringField(FIELD_FILLER, 4))
                .build();
        DescriptorProto nackRequest = DescriptorProto.newBuilder()
                .setName("BenchNackRequest")
                .addField(int64Field(FIELD_FROM_SEQ, 1))
                .addField(int64Field(FIELD_TO_SEQ, 2))
                .build();
        DescriptorProto nackAck = DescriptorProto.newBuilder()
                .setName("BenchNackAck")
                .addField(int32Field(FIELD_REPLAYED, 1))
                .build();
        FileDescriptorProto file = FileDescriptorProto.newBuilder()
                .setName("bench_broadcast_fixture.proto")
                .setPackage(PACKAGE)
                .setSyntax("proto3")
                .addMessageType(subscribeRequest)
                .addMessageType(subscribeAck)
                .addMessageType(frameRequest)
                .addMessageType(frame)
                .addMessageType(nackRequest)
                .addMessageType(nackAck)
                .build();
        return FileDescriptorSet.newBuilder().addFile(file).build().toByteArray();
    }

    /**
     * cmd 映射的 XML 内容（与 {@code protobuf-mapping} 插件生成的格式同构）。
     * <p>
     * 刻意不写 XML 注释：仓库里踩过"XML 注释里出现连续两个减号导致解析失败"，
     * 少写注释就少一个踩点。
     */
    public static String mappingXml() {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<Mapping>\n"
                + "  <File file=\"bench_broadcast_fixture.proto\" package=\"" + PACKAGE + "\">\n"
                + "    <req  cmd=\"" + SUBSCRIBE_CMD + "\" message=\"BenchSubscribeRequest\" />\n"
                + "    <resp cmd=\"" + SUBSCRIBE_CMD + "\" message=\"BenchSubscribeAck\" />\n"
                + "    <req  cmd=\"" + FRAME_CMD + "\" message=\"BenchFrameRequest\" />\n"
                + "    <resp cmd=\"" + FRAME_CMD + "\" message=\"BenchFrame\" />\n"
                + "    <req  cmd=\"" + NACK_CMD + "\" message=\"BenchNackRequest\" />\n"
                + "    <resp cmd=\"" + NACK_CMD + "\" message=\"BenchNackAck\" />\n"
                + "  </File>\n"
                + "</Mapping>\n";
    }

    /**
     * 造一段填充串，把帧体撑到大约 {@code payloadBytes}。
     * <p>
     * <b>为什么是"大约"</b>：帧体还有 seq / 时间戳 / 载荷长度三个字段（各占若干字节），
     * 精确对齐要按 protobuf 的 varint 编码算 —— 那会让"载荷"这件事变成一道算术题，
     * 而它的用途只是"让帧大小可调"。所以按目标字节数造填充，实际大小在报告里由
     * {@link #FIELD_PAYLOAD_BYTES} 与实测字节数共同给出。
     *
     * @param payloadBytes 目标填充字节数；{@code <= 0} 返回空串
     */
    public static String filler(int payloadBytes) {
        if (payloadBytes <= 0) {
            return "";
        }
        // 用可打印字符而不是 0：万一有人把帧体当文本看，也不会看到乱码。
        StringBuilder sb = new StringBuilder(payloadBytes);
        for (int i = 0; i < payloadBytes; i++) {
            sb.append((char) ('a' + (i % 26)));
        }
        return sb.toString();
    }

    private static FieldDescriptorProto int32Field(String name, int number) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
                .setType(FieldDescriptorProto.Type.TYPE_INT32)
                .setJsonName(name)
                .build();
    }

    private static FieldDescriptorProto int64Field(String name, int number) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
                .setType(FieldDescriptorProto.Type.TYPE_INT64)
                .setJsonName(name)
                .build();
    }

    private static FieldDescriptorProto stringField(String name, int number) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
                .setType(FieldDescriptorProto.Type.TYPE_STRING)
                .setJsonName(name)
                .build();
    }
}
