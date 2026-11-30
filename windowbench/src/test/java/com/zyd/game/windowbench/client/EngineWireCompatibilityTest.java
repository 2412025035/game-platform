package com.zyd.game.windowbench.client;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.protobuf.support.ProtobufMessage;
import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.message.cmd.AbstractCmdPbWithSeqRequest;
import com.zyd.game.engine.message.cmd.AbstractCmdPbWithoutSeqRequest;
import com.zyd.game.engine.api.message.cmd.CmdPbResponse;
import com.zyd.game.engine.message.cmd.CmdPbWithSeqMessageCreator;
import com.zyd.game.engine.message.cmd.CmdPbWithoutSeqMessageCreator;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;

/**
 * "自有压测端 ↔ 自有引擎"的<b>线格式兼容</b>回归（本模块 ↔ engine，同 JVM，不走网络）。
 *
 * <h2>它守什么</h2>
 * windowbench 的 {@link MessageCodec} 与 engine 的 {@code CmdPb*} 是同一份字节契约的
 * <b>两处独立实现</b>（engine 侧的 {@code CmdPbCodecs} / {@code CmdPbMessageMapping} 是包内可见的
 * 服务端内部件，本模块也不依赖 engine 的主代码 —— 详见
 * {@code platform/engine/copilot-instructions.md} §十一·一）。两处独立实现最大的风险不是
 * "某一处写错"，而是"<b>两处一起错</b>"：那种情况下各自的自洽用例全绿，线上却互相读不懂。
 *
 * <p>所以这里不用"编了解、解了编"，而是<b>拿对方的实现去跑自己的字节</b>：
 * <ul>
 *   <li>上行：windowbench {@code MessageCodec.encode} 产出的帧，传给 engine 真实的
 *       {@link CmdPbWithoutSeqMessageCreator}，断言 cmd / 消息类型 / 载荷字段都读得出来；</li>
 *   <li>下行：engine 真实的 {@code CmdPbResponse.getData} 写出的帧，传给 windowbench 真实的
 *       {@link MessageCodec.Decoder}，断言 cmd / 载荷都读得出来。</li>
 * </ul>
 * 两条都断言到"语义"（proto 字段值），而不只是"字节长度对"。
 *
 * <h2>服务端口径为什么是"先读 4 字节长度、再读 1 字节类型"</h2>
 * 见 engine 的 {@code AbstractInboundHandler.processOneMessage}：它先按长度前缀切出一个包，
 * 再读 1 字节 msgType 做分发，剩下的 {@code [cmdLen][cmd][payload]} 才交给
 * {@code createReq}。所以本用例剥掉的字节数与真实服务端完全一致 ——
 * 少剥或多剥一个字节都会在这里失败。
 *
 * <h2>为什么用真实 proto 产物而不是自建测试样例</h2>
 * 与 {@link PbCodecTest} 同一个理由：这一层唯一的价值就是"字节和线上一致"，假映射只能证明
 * 代码能跑通。另外还有一条硬理由：{@code ProtobufDescriptorPool} / {@code ProtobufMappingPool}
 * 是<b>进程级单例</b>，往映射池里塞自建条目会破坏 {@code PbCodecTest} 的
 * "池里每个 cmd 都必须查得到类"这条不变量（实测踩到：两条用例因此失败），
 * 所以这里只加载仓库里真实的那两份产物。
 */
public class EngineWireCompatibilityTest {

    private static final String ACCOUNT = "bench-000001";
    private static final long SEED = 123456789L;

    private static PbCodec codec;

    @BeforeClass
    public static void loadRealProto() {
        ProtoFixtures.assumeProtoAssetsAvailable();
        codec = PbCodec.load();
    }

    /**
     * 上行：windowbench 发出的字节，engine 必须读得懂。
     * <p>
     * 载荷用压测端真实的"建请求 → 序列化"路径造（{@code newRequest + encode}），
     * 所以这条覆盖的是真实登录消息，不是手搓的字节。
     */
    @Test
    public void engineParsesTheBytesWindowbenchSends() {
        ProtobufMessage request = codec.newRequest(PbCodec.CMD_TEST_LOGIN);
        request.putString("account", ACCOUNT);
        byte[] payload = codec.encode(request);

        byte[] frame = MessageCodec.encode(
                MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, PbCodec.CMD_TEST_LOGIN, payload);

        // 按服务端口径剥：4 字节长度 → 1 字节 msgType → 余下交给 createReq
        ByteBuf raw = Unpooled.wrappedBuffer(frame);
        int length = raw.readInt();
        assertEquals("长度前缀必须等于其后字节数", frame.length - 4, length);
        assertEquals("消息类型字节必须紧跟长度前缀", MessageTypes.EXTENSION_PROTOBUF_WITHOUT_SEQ, raw.readByte());

        AbstractCmdPbWithoutSeqRequest parsed =
                new CmdPbWithoutSeqMessageCreator(true).createReq(new MyByteBuffer(raw));

        assertEquals("engine 从帧里读出的 cmd 与 windowbench 写入的不一致",
                PbCodec.CMD_TEST_LOGIN, parsed.getCmd());
        assertEquals("engine 从帧里读出的消息类型与 windowbench 写入的不一致",
                MessageTypes.EXTENSION_PROTOBUF_WITHOUT_SEQ, parsed.getMessageType());
        assertEquals("载荷按 proto 解出来的字段值不一致（cmd 边界错位会在这里暴露）",
                ACCOUNT, parsed.toProtobufMessage(codec.requestClass(PbCodec.CMD_TEST_LOGIN))
                        .getString("account"));
    }

    /**
     * 下行：engine 写出的字节，windowbench 必须读得懂。
     * <p>
     * 除了语义断言，还断言"两边对同一 (msgType, cmd, payload) 产出的<b>字节完全相同</b>" ——
     * 这条是长度算法一致性的判据：engine 的 {@code estimateDataLength()} 与 windowbench 的
     * {@code length = 1 + 1 + cmd + payload} 只要有一处不同，帧长就会差，这条立刻失败。
     */
    @Test
    public void windowbenchParsesTheBytesEngineSends() {
        String cmd = PbCodec.CMD_TEST_LOGIN;

        ProtobufMessage body = ProtobufMessage.create(codec.responseClass(cmd));
        body.putInt("resultConst", PbCodec.LOGIN_RESULT_SUCCESS);
        body.putLong("rqstMsgSeed", SEED);

        CmdPbResponse response = new CmdPbWithoutSeqMessageCreator(true).createResp();
        response.setContent(cmd, body);

        byte[] frame;
        ByteBuf data = response.getData(1);
        try {
            frame = ByteBufUtil.getBytes(data);
        } finally {
            // getData 分配的是池化直接内存，不释放会拖到 GC 才还，压测里表现为"内存只涨不落"
            data.release();
        }

        MessageCodec.Decoder decoder = new MessageCodec.Decoder();
        decoder.append(frame, 0, frame.length);
        MessageCodec.Frame parsed = decoder.next();

        assertNotNull("windowbench 解不出 engine 写出的帧（长度前缀或字段顺序不一致）", parsed);
        assertEquals("windowbench 读出的消息类型与 engine 写入的不一致",
                MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, parsed.msgType());
        assertEquals("windowbench 读出的 cmd 与 engine 写入的不一致", cmd, parsed.cmd());

        ProtobufMessage back = ProtobufMessage.create(codec.responseClass(cmd), parsed.payload());
        assertEquals("载荷按 proto 解出来的返回码不一致",
                PbCodec.LOGIN_RESULT_SUCCESS, back.getInt("resultConst"));
        assertEquals("载荷按 proto 解出来的序号种子不一致", SEED, back.getLong("rqstMsgSeed"));

        assertNull("帧尾不应有多余数据（多写了字节会在这里暴露）", decoder.next());
        assertEquals("缓存应被清空", 0, decoder.bufferedBytes());

        assertArrayEquals("两边对同一 (msgType, cmd, payload) 必须产出完全相同的字节 —— "
                        + "长度算法不一致会在这里失败",
                MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, cmd, parsed.payload()),
                frame);
    }

    /**
     * 上行（带序号）：windowbench 发出的<b>带序号帧</b>，engine 必须读得出序号、cmd 与载荷。
     * <p>
     * 这是"帧格式轴"的第二个取值。它值得单独一条，因为带序号的帧<b>多一个字段</b>：
     * 序号插在类型与 cmd 长度之间 —— 位置错一格，engine 就会把序号当 cmd 长度读，
     * 表现是 cmd 变成乱码或载荷整体错位，而两边各自的用例都不会发现。
     */
    @Test
    public void engineParsesTheWithSeqFrameWindowbenchSends() {
        String cmd = PbCodec.CMD_TEST_LOGIN;
        int seq = 123456;

        ProtobufMessage request = codec.newRequest(cmd);
        request.putString("account", ACCOUNT);
        byte[] frame = MessageCodec.encode(
                MessageCodec.TYPE_EXTENSION_WITH_SEQ, seq, cmd, codec.encode(request));

        // 按服务端口径剥：4 字节长度 → 1 字节 msgType → 余下（序号 + cmd + 载荷）交给 createReq
        ByteBuf raw = Unpooled.wrappedBuffer(frame);
        assertEquals("长度前缀必须等于其后字节数", frame.length - 4, raw.readInt());
        assertEquals("带序号帧的消息类型必须是 4",
                MessageTypes.EXTENSION_PROTOBUF_WITH_SEQ, raw.readByte());

        AbstractCmdPbWithSeqRequest parsed =
                new CmdPbWithSeqMessageCreator(true).createReq(new MyByteBuffer(raw));

        assertEquals("engine 从帧里读出的序号与 windowbench 写入的不一致", seq, parsed.getSeq());
        assertEquals("engine 从帧里读出的 cmd 与 windowbench 写入的不一致", cmd, parsed.getCmd());
        assertEquals("载荷按 proto 解出来的字段值不一致（序号位置错一格会在这里暴露）",
                ACCOUNT, parsed.toProtobufMessage(codec.requestClass(cmd)).getString("account"));
    }

    /**
     * 下行（带序号）：engine 写出的带序号帧，windowbench 必须读得出序号（恒 0）与载荷。
     * <p>
     * engine 侧带序号的响应<b>恒写 0</b>（对端按"恒 0"实现的，见 engine 模块文档 §十一），
     * 所以这里断言 seq=0 而不是回写请求的序号 —— 那正是两边必须一致的地方。
     */
    @Test
    public void windowbenchParsesTheWithSeqFrameEngineSends() {
        String cmd = PbCodec.CMD_TEST_LOGIN;

        ProtobufMessage body = ProtobufMessage.create(codec.responseClass(cmd));
        body.putInt("resultConst", PbCodec.LOGIN_RESULT_SUCCESS);

        CmdPbResponse response = new CmdPbWithSeqMessageCreator(true).createResp();
        response.setContent(cmd, body);

        byte[] frame;
        ByteBuf data = response.getData(1);
        try {
            frame = ByteBufUtil.getBytes(data);
        } finally {
            data.release();
        }

        MessageCodec.Decoder decoder = new MessageCodec.Decoder();
        decoder.append(frame, 0, frame.length);
        MessageCodec.Frame parsed = decoder.next();

        assertNotNull("windowbench 解不出 engine 写出的带序号帧", parsed);
        assertEquals("消息类型必须是 4（带序号）", MessageCodec.TYPE_EXTENSION_WITH_SEQ, parsed.msgType());
        assertEquals("engine 的带序号响应恒写 0，windowbench 必须按 0 读", 0, parsed.seq());
        assertEquals("cmd 与 engine 写入的不一致", cmd, parsed.cmd());
        assertEquals("载荷按 proto 解出来的返回码不一致",
                PbCodec.LOGIN_RESULT_SUCCESS,
                ProtobufMessage.create(codec.responseClass(cmd), parsed.payload()).getInt("resultConst"));
        assertNull("帧尾不应有多余数据", decoder.next());

        assertArrayEquals("两边对同一带序号 (msgType, seq, cmd, payload) 必须产出完全相同的字节",
                MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITH_SEQ, parsed.seq(), cmd, parsed.payload()),
                frame);
    }
}
