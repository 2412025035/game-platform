package com.zyd.game.engine.message.benchmark;

import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.message.AbstractMessageCreator;
import com.zyd.game.engine.api.message.MessageCreator;

public class BenchmarkMessageCreator extends AbstractMessageCreator<BenchmarkRequest, BenchmarkResponse> {

    public BenchmarkMessageCreator(boolean isProtobufInput) {
        super(isProtobufInput);
    }

    @Override
    protected MessageCreator<BenchmarkRequest, BenchmarkResponse> getProtobufMessageConverter() {
        return new MessageCreator<BenchmarkRequest, BenchmarkResponse>() {
            @Override
            public BenchmarkRequest createReq(MyByteBuffer byteBuffer) {
                return new BenchmarkRequest(byteBuffer);
            }

            @Override
            public BenchmarkResponse createResp() {
                return new BenchmarkResponse();
            }
        };
    }

    @Override
    protected MessageCreator<BenchmarkRequest, BenchmarkResponse> getJsonMessageConverter() {
        return unSupportConverter();
    }

}
