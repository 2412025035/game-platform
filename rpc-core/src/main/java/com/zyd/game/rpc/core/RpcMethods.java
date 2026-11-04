package com.zyd.game.rpc.core;

import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;

import io.grpc.MethodDescriptor;
import io.grpc.protobuf.ProtoUtils;

/**
 * 传输底座：构造 unary 的 {@link MethodDescriptor}（服务端与客户端共用一份）。
 *
 * <p><b>为什么手写而不是生成</b>：见模块 pom。{@code MethodDescriptor} 只是
 * 「方法名 + 编解码器 + 调用类型」，十几行比给构建加一个 protoc 前置便宜。
 * 代价是方法名要有人维护 —— 所以每个协议面的方法名都被服务端与客户端同时引用，
 * 并由该面的描述符用例核对（服务名与方法名必须与 {@code .proto} 一致）。
 *
 * <p><b>编解码器为什么是 protobuf 的 ProtoUtils</b>：它按消息类型做长度前缀与解析，
 * 与生成代码走同一条路径；换自定义 marshaller 会让「跨语言实现」这条退路消失。
 *
 * <p><b>并发</b>：{@link MethodDescriptor} 不可变，可跨线程共享。
 */
public final class RpcMethods {

    private RpcMethods() {
    }

    /**
     * @param serviceName 全名（例如 {@code zyd.rpc.query.v1.WarZoneQueryService}）
     * @param methodName  方法名（与 {@code .proto} 一致）
     */
    public static MethodDescriptor<DynamicMessage, DynamicMessage> unary(String serviceName, String methodName,
                                                                        Descriptors.Descriptor request,
                                                                        Descriptors.Descriptor response) {
        return descriptor(MethodDescriptor.MethodType.UNARY, serviceName, methodName, request, response);
    }

    private static MethodDescriptor<DynamicMessage, DynamicMessage> descriptor(MethodDescriptor.MethodType type,
                                                                             String serviceName, String methodName,
                                                                             Descriptors.Descriptor request,
                                                                             Descriptors.Descriptor response) {
        return MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
                .setType(type)
                .setFullMethodName(MethodDescriptor.generateFullMethodName(serviceName, methodName))
                .setRequestMarshaller(ProtoUtils.<DynamicMessage>marshaller(
                        DynamicMessage.getDefaultInstance(request)))
                .setResponseMarshaller(ProtoUtils.<DynamicMessage>marshaller(
                        DynamicMessage.getDefaultInstance(response)))
                .build();
    }
}