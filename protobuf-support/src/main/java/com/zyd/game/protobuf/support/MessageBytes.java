package com.zyd.game.protobuf.support;

import java.io.ByteArrayOutputStream;
import java.util.Optional;

/**
 * <b>通用消息字节编解码</b>：把 {@link Message} 序列化成 protobuf 字节，或按消息全限定名解析回消息。
 *
 * <h2>为什么放在 protobuf-support</h2>
 * 「{@code Message} → protobuf 字节」是协议层的通用能力，不属于某个游戏的监听器。
 * 放在这里让 mainserver / crossserver / server-rpc / gm 都能复用同一份实现，
 * 不必各自手写 {@code ByteArrayOutputStream}。
 *
 * <h2>失败语义</h2>
 * <ul>
 *   <li>{@link #encode(Message)}：{@code null} 返回 {@code null}；不可序列化的消息
 *       （例如没有描述符的 {@link HashMessage}）抛出 {@link UnsupportedOperationException}；</li>
 *   <li>{@link #tryEncode(Message)}：显式容忍「不可序列化」的调用边界返回 {@link Optional#empty()}，
 *       其余异常照常抛出 —— 通用工具不默默吞掉所有异常；</li>
 *   <li>{@link #decode(String, byte[])}：按描述符池解析，类型不存在或字节非法抛
 *       {@link ProtobufException}。</li>
 * </ul>
 *
 * <p><b>并发</b>：无状态。
 */
public final class MessageBytes {

    private MessageBytes() {
    }

    /**
     * 序列化一条消息。
     *
     * @param message 消息；{@code null} 返回 {@code null}
     * @return protobuf 字节；{@code message == null} 时为 {@code null}
     * @throws UnsupportedOperationException 消息不支持序列化（无描述符，如 {@link HashMessage}）
     */
    public static byte[] encode(Message message) {
        if (message == null) {
            return null;
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(message.getSerializedSize());
        message.writeTo(buffer);
        return buffer.toByteArray();
    }

    /**
     * 尝试序列化：{@code null} 或不可序列化的消息返回 {@link Optional#empty()}。
     *
     * <p>只容忍「消息本身不支持序列化」这一种情况；其它运行时异常照常抛出。
     *
     * @param message 消息；可为 {@code null}
     * @return 字节；不可用时为空
     */
    public static Optional<byte[]> tryEncode(Message message) {
        if (message == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(encode(message));
        } catch (UnsupportedOperationException e) {
            return Optional.empty();
        }
    }

    /**
     * 按消息全限定名解析一段字节。
     *
     * @param msgClsName 消息全限定名
     * @param payload    序列化字节
     * @return 可读写的消息
     * @throws ProtobufException 类型不存在或字节非法
     */
    public static ProtobufMessage decode(String msgClsName, byte[] payload) {
        return ProtobufMessage.create(msgClsName, payload);
    }

    /**
     * 按消息全限定名解析一段字节（指定偏移与长度）。
     *
     * @param msgClsName 消息全限定名
     * @param payload    承载序列化字节的数组
     * @param offset     起始下标
     * @param length     长度
     * @return 可读写的消息
     * @throws ProtobufException 类型不存在或字节非法
     */
    public static ProtobufMessage decode(String msgClsName, byte[] payload, int offset, int length) {
        return ProtobufMessage.create(msgClsName, payload, offset, length);
    }
}
