package com.zyd.game.engine.message.admin;
import com.zyd.game.engine.api.message.admin.AdminRequest;
import com.zyd.game.engine.api.message.admin.AdminResponse;

import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.message.AbstractMessageCreator;
import com.zyd.game.engine.api.message.MessageCreator;

public class AdminMessageCreator extends AbstractMessageCreator<AdminRequest, AdminResponse> {

    public AdminMessageCreator(boolean isProtobufInput) {
        super(isProtobufInput);
    }

    @Override
    protected MessageCreator<AdminRequest, AdminResponse> getProtobufMessageConverter() {
        return new MessageCreator<AdminRequest, AdminResponse>() {
            @Override
            public AdminRequest createReq(MyByteBuffer byteBuffer) {
                return new AdminRequest_PB(byteBuffer);
            }

            @Override
            public AdminResponse createResp() {
                return new AdminResponse();
            }
        };
    }

    @Override
    protected MessageCreator<AdminRequest, AdminResponse> getJsonMessageConverter() {
        return unSupportConverter();
    }

}
