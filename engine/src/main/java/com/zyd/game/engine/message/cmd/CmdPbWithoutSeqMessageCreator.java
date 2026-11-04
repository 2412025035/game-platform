package com.zyd.game.engine.message.cmd;
import com.zyd.game.engine.api.message.cmd.CmdWireMode;
import com.zyd.game.engine.api.message.cmd.CmdPayloadFormat;
import com.zyd.game.engine.api.message.cmd.CmdPbResponse;

import com.zyd.game.engine.api.message.AbstractMessageCreator;
import com.zyd.game.engine.api.message.MessageCreator;

/**
 * 不带序号 Protobuf 扩展消息的编解码器选择器。
 * <p>
 * 定位：把配置里的"上行是 Protobuf 还是 JSON"翻译成一对具体实现
 * （见 {@link CmdPbCodecs}）。帧格式由本类固定为 {@link CmdWireMode#WITHOUT_SEQ}。
 *
 * @see CmdPbWithSeqMessageCreator
 * @see CmdPayloadFormat
 */
public class CmdPbWithoutSeqMessageCreator extends AbstractMessageCreator<AbstractCmdPbWithoutSeqRequest, CmdPbResponse> {

    public CmdPbWithoutSeqMessageCreator(boolean isProtobufInput) {
        super(isProtobufInput);
    }

    @Override
    protected MessageCreator<AbstractCmdPbWithoutSeqRequest, CmdPbResponse> getProtobufMessageConverter() {
        return CmdPbCodecs.withoutSeq(CmdPayloadFormat.PROTOBUF);
    }

    @Override
    protected MessageCreator<AbstractCmdPbWithoutSeqRequest, CmdPbResponse> getJsonMessageConverter() {
        return CmdPbCodecs.withoutSeq(CmdPayloadFormat.JSON);
    }

}
