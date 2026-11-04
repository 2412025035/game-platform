package com.zyd.game.engine.message.demo;

import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.message.AbstractMessageCreator;
import com.zyd.game.engine.api.message.MessageCreator;

public class DemoMessageCreator extends AbstractMessageCreator<DemoRequest, DemoResponse> {

    public DemoMessageCreator(boolean isProtobufInput) {
        super(isProtobufInput);
    }

    @Override
    protected MessageCreator<DemoRequest, DemoResponse> getProtobufMessageConverter() {
        return new MessageCreator<DemoRequest, DemoResponse>() {
            @Override
            public DemoRequest createReq(MyByteBuffer byteBuffer) {
                return new DemoRequest(byteBuffer);
            }

            @Override
            public DemoResponse createResp() {
                return new DemoResponse();
            }
        };
    }

    @Override
    protected MessageCreator<DemoRequest, DemoResponse> getJsonMessageConverter() {
        return unSupportConverter();
    }

}
