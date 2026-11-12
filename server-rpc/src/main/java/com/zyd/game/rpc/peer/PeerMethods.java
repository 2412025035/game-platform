package com.zyd.game.rpc.peer;

import com.google.protobuf.DynamicMessage;
import com.zyd.game.rpc.core.RpcMethods;

import io.grpc.MethodDescriptor;

/**
 * 通用互调协议的方法定义（服务端与客户端共用一份）。
 *
 * <p><b>名字必须与 {@code .proto} 一致</b>：对不上就是 {@code UNIMPLEMENTED}（客户端看起来像
 * 「服务端没实现」，实际是名字写错）。{@code PeerProtoTest} 会拿描述符核对这些常量。
 */
public final class PeerMethods {

    /** 与 {@code peer.proto} 里的 {@code service PeerCallService} 全名一致。 */
    public static final String SERVICE_NAME = "zyd.rpc.peer.v1.PeerCallService";

    public static final MethodDescriptor<DynamicMessage, DynamicMessage> CALL =
            RpcMethods.unary(SERVICE_NAME, "Call", PeerProto.callRequest(), PeerProto.callReply());

    private PeerMethods() {
    }
}
