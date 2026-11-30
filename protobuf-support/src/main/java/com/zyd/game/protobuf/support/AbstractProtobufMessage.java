package com.zyd.game.protobuf.support;

import java.util.List;

/**
 * {@link ProtobufMessage} 的默认骨架：把协变返回类型的 {@code putXxx} 收敛到
 * {@link AbstractMessage} 的实现上。
 *
 * <h2>为什么这些方法声明成 {@code final}</h2>
 * 它们只是"调父类 + 返回 this"，子类没有理由重写。更重要的是：一旦某个子类重写
 * {@code putInt} 而忘了走 {@link #putValue(String, Object)}，描述符校验、枚举按编号转换、
 * 嵌套消息转换就全被绕过了 —— 而现象是"字段写进去了、序列化出来却没有"。
 * 用 {@code final} 把这条路径固定。
 *
 * <h2>为什么 {@code toString()} 固定成 {@code toString(false)}</h2>
 * {@code toString()} 被用在日志与错误消息里（例如 {@code CmdPayloadFormat} 的
 * {@code describe()}），一条消息打一行才便于 grep。要换行请显式调
 * {@link #toString(boolean)}。
 */
public abstract class AbstractProtobufMessage extends AbstractMessage implements ProtobufMessage {

    @Override
    public final ProtobufMessage getProtobufMessage(String key) {
        return (ProtobufMessage) getValue(key);
    }

    @Override
    public final ProtobufMessage putAll(Message message) {
        super.putAll(message);
        return this;
    }

    @Override
    public final ProtobufMessage putBool(String key, boolean value) {
        super.putBool(key, value);
        return this;
    }

    @Override
    public final ProtobufMessage putBool(String key, Boolean value) {
        super.putBool(key, value);
        return this;
    }

    @Override
    public final ProtobufMessage putByte(String key, byte value) {
        super.putByte(key, value);
        return this;
    }

    @Override
    public final ProtobufMessage putByte(String key, Byte value) {
        super.putByte(key, value);
        return this;
    }

    @Override
    public final ProtobufMessage putShort(String key, short value) {
        super.putShort(key, value);
        return this;
    }

    @Override
    public final ProtobufMessage putShort(String key, Short value) {
        super.putShort(key, value);
        return this;
    }

    @Override
    public final ProtobufMessage putInt(String key, int value) {
        super.putInt(key, value);
        return this;
    }

    @Override
    public final ProtobufMessage putInt(String key, Integer value) {
        super.putInt(key, value);
        return this;
    }

    @Override
    public final ProtobufMessage putLong(String key, long value) {
        super.putLong(key, value);
        return this;
    }

    @Override
    public final ProtobufMessage putLong(String key, Long value) {
        super.putLong(key, value);
        return this;
    }

    @Override
    public final ProtobufMessage putFloat(String key, float value) {
        super.putFloat(key, value);
        return this;
    }

    @Override
    public final ProtobufMessage putFloat(String key, Float value) {
        super.putFloat(key, value);
        return this;
    }

    @Override
    public final ProtobufMessage putDouble(String key, double value) {
        super.putDouble(key, value);
        return this;
    }

    @Override
    public final ProtobufMessage putDouble(String key, Double value) {
        super.putDouble(key, value);
        return this;
    }

    @Override
    public final ProtobufMessage putString(String key, String value) {
        super.putString(key, value);
        return this;
    }

    @Override
    public final ProtobufMessage putArray(String key, Object[] value) {
        super.putArray(key, value);
        return this;
    }

    @Override
    public final ProtobufMessage putByteArray(String key, byte[] value) {
        super.putByteArray(key, value);
        return this;
    }

    @Override
    public final ProtobufMessage putIntArray(String key, int[] value) {
        super.putIntArray(key, value);
        return this;
    }

    @Override
    public final ProtobufMessage putLongArray(String key, long[] value) {
        super.putLongArray(key, value);
        return this;
    }

    @Override
    public final ProtobufMessage putFloatArray(String key, float[] value) {
        super.putFloatArray(key, value);
        return this;
    }

    @Override
    public final ProtobufMessage putDoubleArray(String key, double[] value) {
        super.putDoubleArray(key, value);
        return this;
    }

    @Override
    public final ProtobufMessage putList(String key, List<?> value) {
        super.putList(key, value);
        return this;
    }

    @Override
    public final ProtobufMessage putMessage(String key, Message value) {
        super.putMessage(key, value);
        return this;
    }

    @Override
    public final String toString() {
        return toString(false);
    }
}
