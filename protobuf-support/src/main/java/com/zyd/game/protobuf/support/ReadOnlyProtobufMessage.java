package com.zyd.game.protobuf.support;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.DynamicMessage;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Map.Entry;
import java.util.Set;

/**
 * <b>只读</b>的 protobuf 消息：包着一条已构建的 {@link DynamicMessage}。
 *
 * <h2>它在什么时候出现</h2>
 * 从 {@code getMessage(key)} / {@code getList(key)} 取出的嵌套消息都是这个类型 ——
 * 它们来自一条已经解析好的消息，改它们没有意义（改动不会回到父消息里）。
 * 所以 {@link #putValue(String, Object)} 直接抛 {@link UnsupportedOperationException}：
 * <b>失败要响亮</b>，否则调用方会以为"改好了"，而父消息里一个字都没变。
 *
 * <h2>要改嵌套字段怎么做</h2>
 * <pre>{@code
 * ProtobufMessage sub = parent.createSubMessage("detail");  // 可写的空消息
 * sub.putInt("count", 3);
 * parent.putMessage("detail", sub);                          // 写回父消息（拷贝）
 * }</pre>
 *
 * <p>
 * 并发约定：不可变对象（底层 {@code DynamicMessage} 是不可变的），可安全跨线程共享。
 */
final class ReadOnlyProtobufMessage extends AbstractProtobufMessage {

    /**
     * 按消息全限定名解析一段字节。
     *
     * @param msgClsName 消息全限定名
     * @param byteArray  承载序列化字节的数组
     * @param off        起始下标
     * @param len        长度
     * @throws ProtobufException 类型不存在，或字节不是合法的 protobuf 编码
     */
    static ReadOnlyProtobufMessage create(String msgClsName, byte[] byteArray, int off, int len) {
        Descriptor descriptor = ProtobufDescriptorPool.instance.getDescriptor(msgClsName);
        if (descriptor == null) {
            throw new ProtobufException(String.format(
                    "<ReadOnlyProtobufMessage> message type(%s) not exist!", msgClsName));
        }
        try {
            DynamicMessage dynamicMessage = DynamicMessage.newBuilder(descriptor)
                    .mergeFrom(byteArray, off, len)
                    .build();
            return new ReadOnlyProtobufMessage(dynamicMessage);
        } catch (IOException e) {
            throw new ProtobufException(String.format(
                    "<ReadOnlyProtobufMessage> parse message(%s) failed, length=%s", msgClsName, len), e);
        }
    }

    private final DynamicMessage dynamicMessage;

    ReadOnlyProtobufMessage(DynamicMessage dynamicMessage) {
        this.dynamicMessage = dynamicMessage;
    }

    @Override
    public Object getValue(String key) {
        return DynamicMessageUtil.getField(dynamicMessage, key);
    }

    @Override
    public boolean hasValue(String key) {
        return DynamicMessageUtil.hasField(dynamicMessage, key);
    }

    @Override
    public boolean hasValueActually(String key) {
        return DynamicMessageUtil.hasFieldQuietly(dynamicMessage, key);
    }

    @Override
    public void putValue(String key, Object value) {
        throw new UnsupportedOperationException(
                "只读消息不能改字段（要改请用 createSubMessage 建可写消息，再 putMessage 写回父消息）: key=" + key);
    }

    @Override
    public Set<Entry<String, Object>> entrySet() {
        return DynamicMessageUtil.entrySet(dynamicMessage);
    }

    @Override
    public ProtobufMessage createSubMessage(String key) {
        return ReadWriteProtobufMessage.create(dynamicMessage.getDescriptorForType().getFullName() + '.' + key);
    }

    @Override
    public DynamicMessage toDynamicMessage() {
        return dynamicMessage;
    }

    @Override
    public int getSerializedSize() {
        return dynamicMessage.getSerializedSize();
    }

    @Override
    public void writeTo(OutputStream output) {
        try {
            dynamicMessage.writeTo(output);
        } catch (IOException e) {
            throw new ProtobufException("写 protobuf 字节失败（message="
                    + dynamicMessage.getDescriptorForType().getFullName() + "）", e);
        }
    }

    @Override
    public void convertToJsonStringThenWrite(OutputStream output) {
        try {
            ProtoFiles.writeJson(dynamicMessage, output);
        } catch (IOException e) {
            throw new ProtobufException("写 protobuf JSON 失败", e);
        }
    }

    @Override
    public String toJsonString() {
        return ProtoFiles.toJsonString(dynamicMessage);
    }

    @Override
    public String toString(boolean withNewLineCharacter) {
        return ProtoFiles.toText(withNewLineCharacter, dynamicMessage);
    }
}
