package com.zyd.game.engine.transport.udp;

import com.zyd.game.engine.api.constants.ConfigConst;
import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.transport.udp.UdpClaimRegistry.ClaimResult;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

/**
 * UDP 认领帧与应答帧的<b>字节形状</b>（协议层）。
 *
 * <h2>为什么单独一个类</h2>
 * 这些判断原先散在两处：{@link UdpClaimRegistry}（{@code TOKEN_BYTES} /
 * {@code CLAIM_FRAME_BYTES}）与 {@code UdpInboundHandler}（窥探类型字节）。接线"校验与应答"
 * 时，同一份形状会被写第二遍（服务端要按偏移取 token、要按偏移取版本、要组 6 字节应答），
 * 而<b>两份形状判断必然漂移</b> —— 漂移的表现是"客户端一直收不到应答"或"永远是 BAD_TOKEN"，
 * 两边都不报错。所以把"字节形状"集中到这里，{@link UdpClaimRegistry} 只保留
 * "凭证本身"的不变量（16 字节 / 一次性 / TTL）。
 *
 * <h2>两种帧的形状（协议契约，改前先看设计文档 §3）</h2>
 * <ul>
 *   <li><b>认领帧</b> {@code [4字节长度][UDP_CLAIM=101][1字节版本][16字节 token]} ——
 *       <b>正好 22 字节、独占一个数据报</b>（{@link UdpClaimRegistry#CLAIM_FRAME_BYTES}）；</li>
 *   <li><b>应答帧</b> {@code [4字节长度][UDP_CLAIM_ACK=102][1字节结果码]} —— 正好 6 字节
 *       （{@link #ACK_FRAME_BYTES}）。</li>
 * </ul>
 * <b>应答必须小于认领帧</b>（6 &lt; 22）：反射放大系数 = 应答/请求 &lt; 1（负放大）。
 * 反过来若应答更大，这里就成了一个反射放大器（伪造源地址即可用它刷流量）。
 *
 * <h2>为什么不校验帧里的长度前缀</h2>
 * 认领帧的判据是"<b>数据报</b>正好 22 字节 + 第 5 字节是 {@code UDP_CLAIM}"，
 * 帧内的 4 字节长度前缀<b>不参与判断</b>。理由：数据报边界本身就是权威（它是内核给的），
 * 而前缀是冗余信息 —— 认领帧永远不会被喂进通用分帧（见 {@code UdpInboundHandler}），
 * 所以那个前缀没有任何读者。多校验一条冗余信息只会多一处"两侧不一致"的机会。
 *
 * <h2>可见性</h2>
 * 本类的形状判断与组帧方法对 {@code transport.kcp} <b>公开</b>（{@code public}）：
 * KCP 通道的认领走<b>完全相同的字节形状</b>，只是载体从“独占一个数据报”变成“独占一条 KCP 消息”。
 * 两份形状判断必然漂移，所以 KCP 侧直接复用这里的方法，而不是再写一遍。
 * 对外仍然只把 {@link #VERSION} 当作协议契约 —— 其余方法虽然 {@code public}，但属于引擎内部
 * 协作面（消费方组帧请照 {@link #VERSION} 与文档里的字节形状自己拼，不要依赖这些方法）。
 *
 * <h2>并发约定</h2>
 * 无状态、无字段，全部是纯函数（{@link #ackFrame} 每次新建一个 {@link ByteBuf}，
 * 调用方拥有它的所有权）。因此可以被任意线程调用。
 */
public final class UdpClaimProtocol {

    /**
     * 认领帧里的协议版本。
     * <p>
     * <b>只有一个版本也要校验</b>：版本字节是给将来留的（例如加 AEAD 握手材料）。
     * 不校验的话，一个发 v2 的客户端会被<b>按 v1 静默处理</b> —— 那时"新客户端发的字段被当旧格式
     * 解析"，现象是"认领成功但后续全乱"。校验之后，将来加版本时的失败是<b>响亮</b>的
     * （{@link ClaimResult#BAD_VERSION}）。
     */
    public static final byte VERSION = 1;

    /** 应答帧的总字节数：{@code [4字节长度][1字节类型][1字节结果码]}。 */
    public static final int ACK_FRAME_BYTES = ConfigConst.MESSAGE_BYTE_NUM_SIZE + 2;

    /** 认领帧里 token 的起始偏移（{@code [4字节长度][1字节类型][1字节版本]} 之后）。 */
    private static final int TOKEN_OFFSET = ConfigConst.MESSAGE_BYTE_NUM_SIZE + 2;

    /** 认领帧里版本字节的偏移（{@code [4字节长度][1字节类型]} 之后）。 */
    private static final int VERSION_OFFSET = ConfigConst.MESSAGE_BYTE_NUM_SIZE + 1;

    private UdpClaimProtocol() {
    }

    /**
     * 这个类型字节是不是"认领类"（{@code UDP_CLAIM} 或 {@code UDP_CLAIM_ACK}）。
     * <p>
     * <b>为什么 102 也算</b>：{@code UDP_CLAIM_ACK} 是<b>服务端</b>发的东西，客户端发它是协议错误。
     * 但它必须走同一条"就地处置"的路 —— 否则会落到 {@code getMessageHandler(102)} 上抛
     * {@code IllegalRequestTypeException}，被入站的 catch 接住 → <b>关掉这个会话</b>。
     * 也就是说"客户端发一个 102"会变成"客户端被踢"，而日志只有一条类型异常。
     *
     * @param msgType 数据报第 5 字节的类型；{@code -1} = 数据报太短（不是认领类）
     */
    public static boolean isClaimType(byte msgType) {
        return msgType == MessageTypes.UDP_CLAIM || msgType == MessageTypes.UDP_CLAIM_ACK;
    }

    /**
     * 这个数据报是不是一个<b>形状完整</b>的认领帧。
     * <p>
     * 判据只有两条（见类注释"为什么不校验帧里的长度前缀"）：数据报正好
     * {@link UdpClaimRegistry#CLAIM_FRAME_BYTES} 字节，且第 5 字节是 {@code UDP_CLAIM}。
     *
     * @param content 数据报内容（绝对读取，不动 {@code readerIndex}）
     */
    public static boolean isClaimFrame(ByteBuf content) {
        return content.readableBytes() == UdpClaimRegistry.CLAIM_FRAME_BYTES
                && content.getByte(content.readerIndex() + ConfigConst.MESSAGE_BYTE_NUM_SIZE)
                        == MessageTypes.UDP_CLAIM;
    }

    /**
     * 取出认领帧里的 16 字节 token。
     * <p>
     * <b>前提</b>：调用方已经用 {@link #isClaimFrame} 判过形状（本方法不做长度校验，
     * 越界会抛 {@link IndexOutOfBoundsException} —— 那是编程错误，不是外部输入）。
     *
     * @return 新的 16 字节数组（不是视图：{@code ByteBuf} 的数据报在这条路径上不保留）
     */
    public static byte[] tokenOf(ByteBuf content) {
        byte[] token = new byte[UdpClaimRegistry.TOKEN_BYTES];
        content.getBytes(content.readerIndex() + TOKEN_OFFSET, token);
        return token;
    }

    /** 取出认领帧里的版本字节。前提同 {@link #tokenOf}。 */
    public static byte versionOf(ByteBuf content) {
        return content.getByte(content.readerIndex() + VERSION_OFFSET);
    }

    /**
     * 组一条应答帧（{@link #ACK_FRAME_BYTES} 字节）。
     * <p>
     * <b>所有权交给调用方</b>：返回的 {@link ByteBuf} 是新建的（{@link Unpooled#buffer()}），
     * 写出去之后由 Netty 释放；写失败时调用方必须自己 {@code release()} ——
     * 与 {@code SessionManager.sendResponseToSession} 同一处置。
     *
     * @param result 认领结果；不能为 {@code null}
     */
    public static ByteBuf ackFrame(ClaimResult result) {
        ByteBuf frame = Unpooled.buffer(ACK_FRAME_BYTES, ACK_FRAME_BYTES);
        frame.writeInt(1 + 1);              // 长度前缀 = 类型(1) + 结果码(1)
        frame.writeByte(MessageTypes.UDP_CLAIM_ACK);
        frame.writeByte(resultCode(result));
        return frame;
    }

    /**
     * 结果码（1 字节）与 {@link ClaimResult} 的映射。
     * <p>
     * <b>取值一经上线就是协议契约</b>：客户端按它区分"重新申请"（{@code EXPIRED}）与
     * "客户端实现有 bug"（{@code BAD_TOKEN}），改值会让老客户端把原因读错。
     * 所以映射写在这里一处，并由用例守住（{@code UdpClaimProtocolTest}）。
     */
    static byte resultCode(ClaimResult result) {
        switch (result) {
            case OK:
                return 0;
            case BAD_TOKEN:
                return 1;
            case EXPIRED:
                return 2;
            case ALREADY_USED:
                return 3;
            case BAD_VERSION:
                return 4;
            default:
                // 新增枚举值却忘了给它定结果码时，必须响亮地失败：
                // 静默回一个默认值会让"新原因"在客户端那里显示成另一个原因。
                throw new IllegalArgumentException("<UdpClaimProtocol> 没有为 " + result
                        + " 定义结果码：新增 ClaimResult 时必须同时给它定一个线上取值。");
        }
    }
}
