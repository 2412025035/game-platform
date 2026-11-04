package com.zyd.game.protobuf.support;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor.JavaType;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.util.JsonFormat;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map.Entry;
import java.util.Set;

/**
 * <b>可写</b>的 protobuf 消息：包着 {@link DynamicMessage.Builder}，按需产出快照。
 *
 * <h2>为什么要有"快照 + 脏标记"</h2>
 * {@code getSerializedSize()} 与 {@code writeTo()} 都需要一条<b>已构建</b>的
 * {@code DynamicMessage}（Builder 自己也算不出准确长度）。如果每次取值都 {@code build()}，
 * 一条消息在"填 5 个字段再发一次"的路径上会白白构建多次；如果不缓存，
 * 同一次发送里 {@code getSerializedSize()} 与 {@code writeTo()} 可能看到不同状态
 * （两次之间字段被改），结果是<b>长度字段与实际写出的字节数不符</b>，
 * 而对端只会表现为"帧错位、后续全乱"。
 * <p>
 * 所以这里用脏标记：改字段 → 标记脏；序列化前 → 若脏则重建一次快照，之后复用。
 * 同一次发送里的"长度"与"写出"因此必然来自同一份快照。
 *
 * <h2>为什么"拷贝"语义在这里落地</h2>
 * {@code putArray} / {@code putList} / {@code putMessage} 写入时都会转成
 * protobuf 自己的不可变表示（{@code List} 复制、嵌套消息转 {@code DynamicMessage}）。
 * 也就是说写完之后再改原对象，消息里的值不变 —— 这与 {@link HashMessage} 相反，
 * 接口上已经写明"由实现决定"，两处都要保持各自的语义，不要为了"统一"去改其中一边。
 *
 * <p>
 * 并发约定：内部 {@code DynamicMessage.Builder} <b>非线程安全</b>，一条消息只应在一个线程里使用。
 */
final class ReadWriteProtobufMessage extends AbstractProtobufMessage {

    /** 建一条空的可写消息。 */
    static ReadWriteProtobufMessage create(String msgClsName) {
        return create(msgClsName, null, 0, 0);
    }

    /**
     * 建一条可写消息，并把 {@code byteArray} 里的字节合并进去（{@code byteArray} 为 {@code null} 时留空）。
     *
     * @throws ProtobufException 类型不存在，或字节不是合法的 protobuf 编码
     */
    static ReadWriteProtobufMessage create(String msgClsName, byte[] byteArray, int off, int len) {
        Descriptor descriptor = requireDescriptor(msgClsName);
        try {
            DynamicMessage.Builder builder = DynamicMessage.newBuilder(descriptor);
            if (byteArray != null) {
                builder.mergeFrom(byteArray, off, len);
            }
            return new ReadWriteProtobufMessage(builder);
        } catch (IOException e) {
            throw new ProtobufException(String.format(
                    "<ReadWriteProtobufMessage> parse message(%s) failed, length=%s", msgClsName, len), e);
        }
    }

    /** 从 UTF-8 的 protobuf JSON 字节解析。 */
    static ReadWriteProtobufMessage createFromJsonByteArray(String msgClsName, byte[] byteArray, int off, int len) {
        Descriptor descriptor = requireDescriptor(msgClsName);
        return createFromJsonString(descriptor, new String(byteArray, off, len, StandardCharsets.UTF_8));
    }

    /** 从 protobuf JSON 文本解析。 */
    static ReadWriteProtobufMessage createFromJsonString(String msgClsName, String jsonString) {
        return createFromJsonString(requireDescriptor(msgClsName), jsonString);
    }

    private static ReadWriteProtobufMessage createFromJsonString(Descriptor descriptor, String jsonString) {
        try {
            DynamicMessage.Builder builder = DynamicMessage.newBuilder(descriptor);
            JsonFormat.parser().merge(jsonString, builder);
            return new ReadWriteProtobufMessage(builder);
        } catch (IOException e) {
            throw new ProtobufException(String.format(
                    "<ReadWriteProtobufMessage> parse json of message(%s) failed: %s",
                    descriptor.getFullName(), abbreviate(jsonString)), e);
        }
    }

    private static Descriptor requireDescriptor(String msgClsName) {
        Descriptor descriptor = ProtobufDescriptorPool.instance.getDescriptor(msgClsName);
        if (descriptor == null) {
            // 这个消息几乎总是"描述符集没加载 / 没重新生成"。把类名与两个最可能的原因写进去，
            // 否则调用方看到的是"message type not exist"，会去查映射文件（而映射往往是对的）。
            throw new ProtobufException(String.format(
                    "<ReadWriteProtobufMessage> message type(%s) not exist!"
                            + "（描述符池里没有这个类型：确认 .ds 已包含它，且 loadFiles 已经跑过）",
                    msgClsName));
        }
        return descriptor;
    }

    /** JSON 解析失败时截断回显：完整 JSON 可能很长，而排障只需要看开头。 */
    private static String abbreviate(String text) {
        if (text == null) {
            return "null";
        }
        return text.length() <= 120 ? text : text.substring(0, 120) + "...";
    }

    private final DynamicMessage.Builder builder;
    private DynamicMessage snapshot;
    private boolean changed;

    ReadWriteProtobufMessage(DynamicMessage.Builder builder) {
        this.builder = builder;
        this.changed = true;
    }

    @Override
    public Object getValue(String key) {
        return DynamicMessageUtil.getField(builder, key);
    }

    @Override
    public boolean hasValue(String key) {
        return DynamicMessageUtil.hasField(builder, key);
    }

    @Override
    public boolean hasValueActually(String key) {
        return DynamicMessageUtil.hasFieldQuietly(builder, key);
    }

    @Override
    public void putValue(String key, Object value) {
        DynamicMessageUtil.setField(builder, key, value);
        this.changed = true;
    }

    @Override
    public Set<Entry<String, Object>> entrySet() {
        return DynamicMessageUtil.entrySet(builder);
    }

    @Override
    public ProtobufMessage createSubMessage(String key) {
        FieldDescriptor fieldDescriptor = builder.getDescriptorForType().findFieldByName(key);
        if (fieldDescriptor == null) {
            throw new IllegalArgumentException(String.format("Message does not contain field(%s) in message(%s)!",
                    key, builder.getDescriptorForType().getFullName()));
        }
        if (fieldDescriptor.getJavaType() != JavaType.MESSAGE) {
            throw new IllegalArgumentException(String.format(
                    "<ReadWriteProtobufMessage> Field(%s)'s type not Message!", key));
        }
        return ReadWriteProtobufMessage.create(fieldDescriptor.getMessageType().getFullName());
    }

    @Override
    public DynamicMessage toDynamicMessage() {
        checkSnapshot();
        return snapshot;
    }

    @Override
    public int getSerializedSize() {
        checkSnapshot();
        return snapshot.getSerializedSize();
    }

    @Override
    public void writeTo(OutputStream output) {
        checkSnapshot();
        try {
            snapshot.writeTo(output);
        } catch (IOException e) {
            throw new ProtobufException("写 protobuf 字节失败（message="
                    + snapshot.getDescriptorForType().getFullName() + "）", e);
        }
    }

    @Override
    public void convertToJsonStringThenWrite(OutputStream output) {
        checkSnapshot();
        try {
            ProtoFiles.writeJson(snapshot, output);
        } catch (IOException e) {
            throw new ProtobufException("写 protobuf JSON 失败", e);
        }
    }

    @Override
    public String toJsonString() {
        checkSnapshot();
        return ProtoFiles.toJsonString(snapshot);
    }

    @Override
    public String toString(boolean withNewLineCharacter) {
        checkSnapshot();
        return ProtoFiles.toText(withNewLineCharacter, snapshot);
    }

    private void checkSnapshot() {
        if (changed) {
            snapshot = builder.build();
            changed = false;
        }
    }
}
