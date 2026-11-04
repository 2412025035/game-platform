package com.zyd.game.protobuf.support;

import java.lang.reflect.Array;
import java.util.List;
import java.util.Map.Entry;

/**
 * {@link Message} 的默认实现骨架：把所有 {@code getXxx} / {@code putXxx} 收敛到
 * {@link #getValue(String)} 与 {@link #putValue(String, Object)} 两个原语上。
 *
 * <h2>为什么这些方法放在抽象类而不是接口默认方法里</h2>
 * 接口默认方法不能改返回类型协变（{@code ProtobufMessage} 要把 {@code putInt} 的返回类型
 * 收窄成 {@code ProtobufMessage} 以支持链式调用），也不能声明为 {@code final}
 * （防止子类无意间绕过 {@code putValue} 的类型校验）。抽象类两者都能做。
 *
 * <h2>取值语义（改了会破坏所有调用方）</h2>
 * <ul>
 *   <li>数值 getter 走 {@link Number}，所以 int32 字段用 {@code getLong} 取也能拿到值；</li>
 *   <li>字段不存在时抛 {@link NullPointerException}（{@code Key NOT Exist! key=...}），
 *       而不是返回 0 / null —— 理由见 {@link Message} 的接口说明；</li>
 *   <li>{@link #getString(String)} 是<b>唯一</b>不抛异常的 getter：它直接强转 {@code getValue}
 *       的结果，不存在时返回 {@code null}。这是既成行为，改它会让"可选字符串字段"的
 *       现有代码全部开始抛异常。</li>
 * </ul>
 */
public abstract class AbstractMessage implements Message {

    @Override
    public Message putAll(Message message) {
        for (Entry<String, Object> e : message.entrySet()) {
            putValue(e.getKey(), e.getValue());
        }
        return this;
    }

    @Override
    public boolean getBool(String key) {
        Boolean value = (Boolean) getValue(key);
        if (value == null) {
            throwKeyNotExistException(key);
        }
        return value.booleanValue();
    }

    @Override
    public byte getByte(String key) {
        Number value = (Number) getValue(key);
        if (value == null) {
            throwKeyNotExistException(key);
        }
        return value.byteValue();
    }

    @Override
    public short getShort(String key) {
        Number value = (Number) getValue(key);
        if (value == null) {
            throwKeyNotExistException(key);
        }
        return value.shortValue();
    }

    @Override
    public int getInt(String key) {
        Number value = (Number) getValue(key);
        if (value == null) {
            throwKeyNotExistException(key);
        }
        return value.intValue();
    }

    @Override
    public long getLong(String key) {
        Number value = (Number) getValue(key);
        if (value == null) {
            throwKeyNotExistException(key);
        }
        return value.longValue();
    }

    @Override
    public float getFloat(String key) {
        Number value = (Number) getValue(key);
        if (value == null) {
            throwKeyNotExistException(key);
        }
        return value.floatValue();
    }

    @Override
    public double getDouble(String key) {
        Number value = (Number) getValue(key);
        if (value == null) {
            throwKeyNotExistException(key);
        }
        return value.doubleValue();
    }

    @Override
    public String getString(String key) {
        return (String) getValue(key);
    }

    @Override
    public Object[] getArray(String key) {
        List<?> list = (List<?>) getValue(key);
        return list == null ? null : list.toArray();
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T> T[] getArray(String key, Class<? extends T[]> clazz) {
        List<?> list = (List<?>) getValue(key);
        if (list == null) {
            return null;
        }
        T[] result = (T[]) Array.newInstance(clazz.getComponentType(), list.size());
        int i = 0;
        for (Object obj : list) {
            result[i] = (T) obj;
            i++;
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T> List<T> getList(String key) {
        return (List<T>) getValue(key);
    }

    @Override
    public Message getMessage(String key) {
        return (Message) getValue(key);
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T> T getCastedValue(String key) {
        return (T) getValue(key);
    }

    @Override
    public Message putBool(String key, boolean value) {
        putValue(key, value);
        return this;
    }

    @Override
    public Message putBool(String key, Boolean value) {
        putValue(key, value);
        return this;
    }

    @Override
    public Message putByte(String key, byte value) {
        putValue(key, value);
        return this;
    }

    @Override
    public Message putByte(String key, Byte value) {
        putValue(key, value);
        return this;
    }

    @Override
    public Message putShort(String key, short value) {
        putValue(key, value);
        return this;
    }

    @Override
    public Message putShort(String key, Short value) {
        putValue(key, value);
        return this;
    }

    @Override
    public Message putInt(String key, int value) {
        putValue(key, value);
        return this;
    }

    @Override
    public Message putInt(String key, Integer value) {
        putValue(key, value);
        return this;
    }

    @Override
    public Message putLong(String key, long value) {
        putValue(key, value);
        return this;
    }

    @Override
    public Message putLong(String key, Long value) {
        putValue(key, value);
        return this;
    }

    @Override
    public Message putFloat(String key, float value) {
        putValue(key, value);
        return this;
    }

    @Override
    public Message putFloat(String key, Float value) {
        putValue(key, value);
        return this;
    }

    @Override
    public Message putDouble(String key, double value) {
        putValue(key, value);
        return this;
    }

    @Override
    public Message putDouble(String key, Double value) {
        putValue(key, value);
        return this;
    }

    @Override
    public Message putString(String key, String value) {
        putValue(key, value);
        return this;
    }

    @Override
    public Message putArray(String key, Object[] value) {
        putValue(key, value);
        return this;
    }

    @Override
    public Message putByteArray(String key, byte[] value) {
        putValue(key, value);
        return this;
    }

    @Override
    public Message putIntArray(String key, int[] value) {
        putValue(key, value);
        return this;
    }

    @Override
    public Message putLongArray(String key, long[] value) {
        putValue(key, value);
        return this;
    }

    @Override
    public Message putFloatArray(String key, float[] value) {
        putValue(key, value);
        return this;
    }

    @Override
    public Message putDoubleArray(String key, double[] value) {
        putValue(key, value);
        return this;
    }

    @Override
    public Message putList(String key, List<?> value) {
        putValue(key, value);
        return this;
    }

    @Override
    public Message putMessage(String key, Message value) {
        putValue(key, value);
        return this;
    }

    private void throwKeyNotExistException(String key) {
        throw new NullPointerException(String.format("Key NOT Exist! key=%s", key));
    }
}
