package com.zyd.game.engine.message.cmd;
import com.zyd.game.engine.api.message.cmd.CmdWireMode;
import com.zyd.game.engine.api.message.cmd.CmdPayloadFormat;
import com.zyd.game.engine.api.message.cmd.CmdPbResponse;

import com.zyd.game.engine.api.message.AbstractMessageCreator;
import com.zyd.game.engine.api.message.MessageCreator;

/**
 * 带序号 Protobuf 扩展消息的编解码器选择器。
 * <p>
 * 定位：把配置里的"上行是 Protobuf 还是 JSON"翻译成一对具体实现
 * （见 {@link CmdPbCodecs}）。帧格式由本类固定为 {@link CmdWireMode#WITH_SEQ}。
 * <p>
 * <b>为什么这个类还在</b>：它是 {@code CmdPbWithSeqMessageHandler} 与
 * {@code CmdPbWithoutSeqMessageHandler} 在构造期选择的入口，也是"带不带序号"在
 * 处理器侧的落点。载荷格式的具体实现细节已经全部下沉到 {@link CmdPayloadFormat}，
 * 本类只剩"选一对实现"这一件事。
 *
 * @see CmdPbWithoutSeqMessageCreator
 * @see CmdPayloadFormat
 */
public class CmdPbWithSeqMessageCreator extends AbstractMessageCreator<AbstractCmdPbWithSeqRequest, CmdPbResponse> {

    public CmdPbWithSeqMessageCreator(boolean isProtobufInput) {
        super(isProtobufInput);
    }

    @Override
    protected MessageCreator<AbstractCmdPbWithSeqRequest, CmdPbResponse> getProtobufMessageConverter() {
        return CmdPbCodecs.withSeq(CmdPayloadFormat.PROTOBUF);
    }

    @Override
    protected MessageCreator<AbstractCmdPbWithSeqRequest, CmdPbResponse> getJsonMessageConverter() {
        return CmdPbCodecs.withSeq(CmdPayloadFormat.JSON);
    }

}
