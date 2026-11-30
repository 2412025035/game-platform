package com.zyd.game.protobuf.support;

import java.io.OutputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;

/**
 * {@link Message} 的哈希表实现：没有描述符，字段就是键值对。
 *
 * <h2>它能做什么、不能做什么</h2>
 * <ul>
 *   <li><b>能</b>：攒字段、{@code putAll} 搬运、{@code toString} 打印（日志上下文、测试样例）；</li>
 *   <li><b>不能</b>：序列化。{@link #getSerializedSize()} / {@link #writeTo(OutputStream)}
 *       抛 {@link UnsupportedOperationException} —— 没有描述符就没有字节布局，
 *       硬造一份"看起来能发"的字节只会让错误推迟到对端解析时才暴露。</li>
 * </ul>
 *
 * <h2>两个与 protobuf 实现不同的语义（换实现时最容易踩）</h2>
 * <ul>
 *   <li><b>值直接持有引用</b>：{@code putArray} / {@code putList} 之后改原对象会同步到消息里，
 *       而 {@code ProtobufMessage} 会拷贝；</li>
 *   <li><b>{@code hasValue} 就是"键存在"</b>：没有 proto3 那套存在性规则，
 *       所以 {@link #hasValueActually(String)} 与它等价。</li>
 * </ul>
 *
 * <p>
 * 并发约定：内部是 {@link HashMap}，<b>非线程安全</b>。一条消息只应在一个线程里使用。
 */
public class HashMessage extends AbstractMessage implements Message {

    private final Map<String, Object> map = new HashMap<>();

    @Override
    public Object getValue(String key) {
        return map.get(key);
    }

    @Override
    public boolean hasValue(String key) {
        return map.containsKey(key);
    }

    @Override
    public boolean hasValueActually(String key) {
        return map.containsKey(key);
    }

    @Override
    public void putValue(String key, Object value) {
        map.put(key, value);
    }

    @Override
    public Set<Entry<String, Object>> entrySet() {
        return map.entrySet();
    }

    @Override
    public int getSerializedSize() {
        throw new UnsupportedOperationException("HashMessage 没有描述符，无法序列化");
    }

    @Override
    public void writeTo(OutputStream output) {
        throw new UnsupportedOperationException("HashMessage 没有描述符，无法序列化");
    }

    /**
     * 打印成 {@code {key=value, ...}}。
     * <p>
     * 数组用 {@link Arrays#toString} 展开而不是打印成 {@code [Ljava.lang.Object;@1b6d3586} ——
     * 这条输出主要用于排障，看不出来是什么就等于没打。
     */
    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append("HashMessage{").append("map=");
        appendMap(sb, map);
        return sb.append('}').toString();
    }

    private static void appendMap(StringBuilder sb, Map<?, ?> map) {
        Iterator<? extends Entry<?, ?>> i = map.entrySet().iterator();
        if (!i.hasNext()) {
            sb.append("{}");
            return;
        }
        sb.append('{');
        for (; ; ) {
            Entry<?, ?> e = i.next();
            sb.append(objectToString(e.getKey()));
            sb.append('=');
            sb.append(objectToString(e.getValue()));
            if (!i.hasNext()) {
                sb.append('}');
                return;
            }
            sb.append(',').append(' ');
        }
    }

    private static String objectToString(Object obj) {
        if (obj != null && obj.getClass().isArray()) {
            if (obj instanceof boolean[]) {
                return Arrays.toString((boolean[]) obj);
            } else if (obj instanceof byte[]) {
                return Arrays.toString((byte[]) obj);
            } else if (obj instanceof char[]) {
                return Arrays.toString((char[]) obj);
            } else if (obj instanceof short[]) {
                return Arrays.toString((short[]) obj);
            } else if (obj instanceof int[]) {
                return Arrays.toString((int[]) obj);
            } else if (obj instanceof float[]) {
                return Arrays.toString((float[]) obj);
            } else if (obj instanceof long[]) {
                return Arrays.toString((long[]) obj);
            } else if (obj instanceof double[]) {
                return Arrays.toString((double[]) obj);
            } else if (obj instanceof Object[]) {
                return Arrays.toString((Object[]) obj);
            }
        }
        return String.valueOf(obj);
    }
}
