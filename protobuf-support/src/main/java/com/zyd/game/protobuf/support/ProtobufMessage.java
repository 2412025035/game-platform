package com.zyd.game.protobuf.support;

import com.google.protobuf.DynamicMessage;

import java.io.OutputStream;
import java.util.List;

/**
 * 按 protobuf <b>描述符</b>动态读写的消息（字段名访问，不需要为每个 proto 消息生成 Java 类）。
 *
 * <h2>两个实现，用途不同（选错会在运行期才炸）</h2>
 * <ul>
 *   <li>{@link #create(String)} / {@link #create(String, byte[])} → <b>可写</b>实现：
 *       底层是 {@code DynamicMessage.Builder}，能 {@code putXxx}，也能序列化。
 *       它把结果缓存成快照，改字段会让快照失效并在下次序列化时重建；</li>
 *   <li>解析出的<b>只读</b>实现：{@code putXxx} 抛 {@link UnsupportedOperationException}。
 *       它出现在 {@code getMessage} / {@code getList} 取出的嵌套消息上 ——
 *       想改嵌套字段，用 {@link #createSubMessage(String)} 建一个可写的同类型消息，
 *       改完再 {@code putMessage} 回去。</li>
 * </ul>
 *
 * <h2>类型不存在时抛什么</h2>
 * {@link #create(String)} 在描述符池里找不到该类型时抛 {@link ProtobufException}，
 * 消息里带上类名。这个失败几乎总是"描述符集没加载/没重新生成"，而不是协议写错 ——
 * 所以异常里要能直接看到类名，才能反查是哪一份 {@code .ds} 缺了它。
 *
 * <h2>枚举字段的读写约定</h2>
 * 读出来是 {@code int}（枚举的编号），写进去接受任何 {@link Number}（按编号查值）。
 * 这样做是因为业务侧判断"结果码"时只想比数字，而 protobuf 的
 * {@code EnumValueDescriptor} 在跨版本、跨描述符集时不好比较。
 *
 * <p>
 * 并发约定：可写实现内部持有 {@code DynamicMessage.Builder}（有状态、非线程安全），
 * 只应在一个线程里使用；跨线程传递请先序列化。
 */
public interface ProtobufMessage extends Message {

    /**
     * 按消息全限定名建一条<b>空的可写</b>消息（例如 {@code app.cs.user.TestLoginResponse}）。
     *
     * @param msgClsName 消息全限定名（由 cmd 映射池给出）
     * @throws ProtobufException 描述符池里没有这个类型
     */
    static ProtobufMessage create(String msgClsName) {
        return ReadWriteProtobufMessage.create(msgClsName);
    }

    /**
     * 按消息全限定名解析一段字节。
     *
     * @param msgClsName 消息全限定名
     * @param byteArray  承载序列化字节的数组
     * @throws ProtobufException 类型不存在或字节不是合法的 protobuf 编码
     */
    static ProtobufMessage create(String msgClsName, byte[] byteArray) {
        return create(msgClsName, byteArray, 0, byteArray.length);
    }

    /**
     * 按消息全限定名解析一段字节（指定偏移与长度，避免为载荷切一份新数组）。
     *
     * @param msgClsName 消息全限定名
     * @param byteArray  承载序列化字节的数组
     * @param off        起始下标
     * @param len        长度
     * @throws ProtobufException 类型不存在或字节不是合法的 protobuf 编码
     */
    static ProtobufMessage create(String msgClsName, byte[] byteArray, int off, int len) {
        return ReadWriteProtobufMessage.create(msgClsName, byteArray, off, len);
    }

    /**
     * 从 protobuf <b>JSON</b> 文本解析（UTF-8 字节）。
     *
     * @param msgClsName    消息全限定名
     * @param jsonByteArray UTF-8 的 JSON 文本
     */
    static ProtobufMessage createFromJsonByteArray(String msgClsName, byte[] jsonByteArray) {
        return createFromJsonByteArray(msgClsName, jsonByteArray, 0, jsonByteArray.length);
    }

    /**
     * 从 protobuf <b>JSON</b> 文本解析（UTF-8 字节，指定偏移与长度）。
     *
     * @param msgClsName    消息全限定名
     * @param jsonByteArray UTF-8 的 JSON 文本
     * @param off           起始下标
     * @param len           长度
     */
    static ProtobufMessage createFromJsonByteArray(String msgClsName, byte[] jsonByteArray, int off, int len) {
        return ReadWriteProtobufMessage.createFromJsonByteArray(msgClsName, jsonByteArray, off, len);
    }

    /**
     * 从 protobuf <b>JSON</b> 文本解析。
     *
     * @param msgClsName 消息全限定名
     * @param jsonString JSON 文本
     */
    static ProtobufMessage createFromJsonString(String msgClsName, String jsonString) {
        return ReadWriteProtobufMessage.createFromJsonString(msgClsName, jsonString);
    }

    /**
     * 按<b>字段名</b>建一条同类型的空消息，用于填一个嵌套消息字段。
     * <p>
     * 为什么不直接改 {@code getMessage(key)} 拿到的对象：那个是只读的（见接口说明）。
     *
     * @param key 嵌套消息字段名
     * @throws IllegalArgumentException 字段不存在，或字段类型不是 message
     */
    ProtobufMessage createSubMessage(String key);

    /** 底层 protobuf 消息（序列化、与 protobuf 原生 API 互操作时用）。 */
    DynamicMessage toDynamicMessage();

    /**
     * 把 JSON 形式写进输出流（与 {@link #toJsonString()} 同一套打印器配置）。
     * <p>
     * 单独提供"写流"而不是让调用方 {@code toJsonString().getBytes()}，
     * 是为了在 JSON 载荷路径上少一次 String 到 byte[] 的整份拷贝。
     */
    void convertToJsonStringThenWrite(OutputStream output);

    /**
     * protobuf JSON 形式。
     * <p>
     * <b>打印器配置是线格式的一部分</b>：枚举打印成数字、省略无意义空白、包含默认值字段。
     * 三处任一改动都会让 JSON 载荷的字节变化 —— 服务端与压测端若不同步，会表现为
     * "读到缺字段的消息"而不是报错。
     */
    String toJsonString();

    /**
     * protobuf 文本形式（{@code TextFormat}），供日志使用。
     *
     * @param withNewLineCharacter 是否保留换行；{@code false} 时把换行替换成空格，
     *                             让一条消息能打在一行日志里
     */
    String toString(boolean withNewLineCharacter);

    /** {@code getMessage} 的协变版本：直接返回 {@link ProtobufMessage}，省掉一次强转。 */
    ProtobufMessage getProtobufMessage(String key);

    // ------------------------------------------------------------------
    // 协变返回类型：让 putXxx 可以链式调用（create(...).putInt(...).putString(...)）
    // ------------------------------------------------------------------

    @Override
    ProtobufMessage putAll(Message message);

    @Override
    ProtobufMessage putBool(String key, boolean value);

    @Override
    ProtobufMessage putBool(String key, Boolean value);

    @Override
    ProtobufMessage putByte(String key, byte value);

    @Override
    ProtobufMessage putByte(String key, Byte value);

    @Override
    ProtobufMessage putShort(String key, short value);

    @Override
    ProtobufMessage putShort(String key, Short value);

    @Override
    ProtobufMessage putInt(String key, int value);

    @Override
    ProtobufMessage putInt(String key, Integer value);

    @Override
    ProtobufMessage putLong(String key, long value);

    @Override
    ProtobufMessage putLong(String key, Long value);

    @Override
    ProtobufMessage putFloat(String key, float value);

    @Override
    ProtobufMessage putFloat(String key, Float value);

    @Override
    ProtobufMessage putDouble(String key, double value);

    @Override
    ProtobufMessage putDouble(String key, Double value);

    @Override
    ProtobufMessage putString(String key, String value);

    /** 与 {@link Message#putArray} 同语义：protobuf 实现<b>会拷贝</b>，之后改原数组不影响消息。 */
    @Override
    ProtobufMessage putArray(String key, Object[] value);

    @Override
    ProtobufMessage putByteArray(String key, byte[] value);

    @Override
    ProtobufMessage putIntArray(String key, int[] value);

    @Override
    ProtobufMessage putLongArray(String key, long[] value);

    @Override
    ProtobufMessage putFloatArray(String key, float[] value);

    @Override
    ProtobufMessage putDoubleArray(String key, double[] value);

    /** 与 {@link Message#putList} 同语义：protobuf 实现<b>会拷贝</b>。 */
    @Override
    ProtobufMessage putList(String key, List<?> value);

    /** 与 {@link Message#putMessage} 同语义：protobuf 实现<b>会拷贝</b>（转成 DynamicMessage 快照）。 */
    @Override
    ProtobufMessage putMessage(String key, Message value);
}
