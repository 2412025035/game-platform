package com.zyd.game.engine.message.cmd;

import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.message.cmd.CmdPayloadFormat;
import com.zyd.game.engine.api.message.cmd.CmdPbRequest;
import com.zyd.game.engine.api.message.cmd.CmdRequest;
import com.zyd.game.engine.api.message.cmd.CmdWireMode;
import com.zyd.game.protobuf.support.ProtobufMessage;

/**
 * 扩展 Protobuf 请求的<b>唯一</b>帧解析实现。
 * <p>
 * 帧布局（读指针依次前进）：
 * <pre>
 *   WITH_SEQ    : [4字节序号][cmd: 长度前缀 + UTF-8][载荷字节]
 *   WITHOUT_SEQ : [cmd: 长度前缀 + UTF-8][载荷字节]
 * </pre>
 * 两个"轴"都由构造参数决定：{@link CmdWireMode} 决定要不要先读序号，
 * {@link CmdPayloadFormat} 决定 cmd 的长度前缀宽度与载荷的解析方式。
 * <p>
 * <b>为什么解析放在基类而不是各实现类里</b>：上一版有 4 个 {@code *_FromPB} / {@code *_FromJson}
 * 类，每个都抄了一遍"读序号 / 读 cmd / 记下载荷切片"，其中 2 个抄的是 PB 的前缀宽度、
 * 另外 2 个是 JSON 的。4 份里改错 1 份不会编译失败、只会让那种组合的 cmd 边界错位。
 * <p>
 * <b>载荷为什么记"数组 + 下标 + 长度"而不是复制出来</b>：解析时并不知道业务会不会用到这条消息
 * （例如序号校验不过就直接关会话），复制一份等于给每条被丢弃的请求都做一次内存分配。
 * 真正解析成消息的时机由调用方决定（{@link CmdPbRequest#toProtobufMessage(String)}）。
 * <p>
 * <b>前置条件</b>：底层 {@link MyByteBuffer} 必须是<b>堆</b>缓冲 —— 载荷切片用
 * {@link MyByteBuffer#array()} 取底层数组，直接内存缓冲区上该方法是
 * {@code UnsupportedOperationException}。这个约束来自 {@code MyByteBuffer}，不是本类引入的。
 */
abstract class AbstractCmdPbRequest extends CmdRequest implements CmdPbRequest {

    private final CmdWireMode wireMode;
    private final CmdPayloadFormat format;
    private final int seq;
    private final String cmd;
    private final byte[] payloadBytes;
    private final int payloadOff;
    private final int payloadLen;

    protected AbstractCmdPbRequest(MyByteBuffer input, CmdWireMode wireMode, CmdPayloadFormat format) {
        this.wireMode = wireMode;
        this.format = format;
        this.seq = wireMode.hasSeq() ? input.getInt() : 0;
        this.cmd = input.getPrefixedString(format.cmdPrefixLength());
        // 顺序不能改：array() 取底层数组，arrayOffset()+position()/remaining() 是"读完 seq 与 cmd 之后"的位置。
        // 三个值必须来自同一个读指针状态，否则载荷切片会包含 cmd 的字节。
        // 池化堆缓冲的 arrayOffset() 通常非 0（Arena 切块），必须计入，否则 PB 载荷整体错位。
        this.payloadBytes = input.array();
        this.payloadOff = input.arrayOffset() + input.position();
        this.payloadLen = input.remaining();
    }

    @Override
    public final byte getMessageType() {
        return wireMode.messageType();
    }

    @Override
    public final String getCmd() {
        return cmd;
    }

    @Override
    public final ProtobufMessage toProtobufMessage(String msgClsName) {
        return format.decode(msgClsName, payloadBytes, payloadOff, payloadLen);
    }

    /**
     * 读到的序号；无序号帧恒为 0（不会有人读它，见 {@link AbstractCmdPbWithoutSeqRequest}）。
     */
    protected final int seq() {
        return seq;
    }

}
