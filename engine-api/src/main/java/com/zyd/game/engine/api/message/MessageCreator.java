package com.zyd.game.engine.api.message;

import com.zyd.game.engine.api.buffer.MyByteBuffer;

/**
 * 消息创建器接口。我把"反序列化请求 + 创建响应"收在一处，格式差异由实现决定。
 * <p>
 * 根据配置可以选择 Protobuf 或 JSON 作为序列化格式。
 *
 * @param <REQ>  请求类型
 * @param <RESP> 响应类型
 * @see AbstractMessageCreator
 */
public interface MessageCreator<REQ, RESP> {
    REQ createReq(MyByteBuffer byteBuffer);

    RESP createResp();
}