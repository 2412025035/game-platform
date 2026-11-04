package com.zyd.game.engine.message.pingpong;
import com.zyd.game.engine.api.message.pingpong.PingPongRequest;
import com.zyd.game.engine.api.message.pingpong.PingPongResponse;

import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.message.AbstractMessageCreator;
import com.zyd.game.engine.api.message.MessageCreator;

public class PingPongMessageCreator extends AbstractMessageCreator<PingPongRequest, PingPongResponse> {
    // ping-pong调用很频繁，使用线程变量来减少对象的创建
    private final ThreadLocal<PingPongRequest_FromPB> requestCache_pb = ThreadLocal.withInitial(PingPongRequest_FromPB::new);
    private final ThreadLocal<PingPongResponse_ToPB> responseCache_pb = ThreadLocal.withInitial(PingPongResponse_ToPB::new);
    private final ThreadLocal<PingPongRequest_FromJson> requestCache_json = ThreadLocal.withInitial(PingPongRequest_FromJson::new);
    private final ThreadLocal<PingPongResponse_ToJson> responseCache_json = ThreadLocal.withInitial(PingPongResponse_ToJson::new);

    public PingPongMessageCreator(boolean isProtobufInput) {
        super(isProtobufInput);
    }

    @Override
    protected MessageCreator<PingPongRequest, PingPongResponse> getProtobufMessageConverter() {
        return new MessageCreator<PingPongRequest, PingPongResponse>() {
            @Override
            public PingPongRequest createReq(MyByteBuffer byteBuffer) {
                PingPongRequest_FromPB pingPongRequestFromPB = requestCache_pb.get();
                pingPongRequestFromPB.setInputBuffer(byteBuffer);
                return pingPongRequestFromPB;
            }

            @Override
            public PingPongResponse createResp() {
                return responseCache_pb.get();
            }
        };
    }

    @Override
    protected MessageCreator<PingPongRequest, PingPongResponse> getJsonMessageConverter() {
        return new MessageCreator<PingPongRequest, PingPongResponse>() {
            @Override
            public PingPongRequest createReq(MyByteBuffer byteBuffer) {
                PingPongRequest_FromJson pingPongRequest_fromJson = requestCache_json.get();
                pingPongRequest_fromJson.setInputBuffer(byteBuffer);
                return pingPongRequest_fromJson;
            }

            @Override
            public PingPongResponse createResp() {
                return responseCache_json.get();
            }
        };
    }

}
