package com.zyd.game.engine.api.message;

import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.message.MessageCreator;

/**
 * 消息创建器抽象基类。我让它按配置在 Protobuf / JSON 之间选，子类只提供两种格式的具体实现。
 * <p>
 * 子类需实现 {@link #getProtobufMessageConverter()} 和 {@link #getJsonMessageConverter()}
 * 提供两种格式的具体创建器实现。
 *
 * @param <REQ>  请求类型
 * @param <RESP> 响应类型
 * @see MessageCreator
 */
public abstract class AbstractMessageCreator<REQ, RESP> implements MessageCreator<REQ, RESP> {
    private static final MessageCreator<?, ?> UNSUPPORT_CONVERTER = new MessageCreator<Object, Object>() {
        @Override
        public Object createReq(MyByteBuffer byteBuffer) {
            throw new UnsupportedOperationException("this is unSupport to convert!");
        }

        @Override
        public Object createResp() {
            throw new UnsupportedOperationException("this is unSupport to create!");
        }
    };

    private final MessageCreator<REQ, RESP> messageCreator;

    public AbstractMessageCreator(boolean isProtobufInput) {
        this.messageCreator = isProtobufInput ? getProtobufMessageConverter() : getJsonMessageConverter();
    }

    @Override
    public REQ createReq(MyByteBuffer byteBuffer) {
        return this.messageCreator.createReq(byteBuffer);
    }

    @Override
    public RESP createResp() {
        return this.messageCreator.createResp();
    }

    protected abstract MessageCreator<REQ, RESP> getProtobufMessageConverter();

    protected abstract MessageCreator<REQ, RESP> getJsonMessageConverter();

    @SuppressWarnings("unchecked")
    protected final <T1, T2> MessageCreator<T1, T2> unSupportConverter() {
        return (MessageCreator<T1, T2>) UNSUPPORT_CONVERTER;
    }
}