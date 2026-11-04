package com.zyd.game.protobuf.support;

import java.io.OutputStream;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 与具体协议无关的<b>消息抽象</b>：按字段名读写，{@code putAll} 在同类消息之间搬运字段。
 *
 * <h2>它为什么存在（而不是到处直接用 protobuf 的 Message）</h2>
 * 业务侧写一条响应时只需要"把 {@code resultConst} 填成 0"这种动作，不需要知道
 * 背后是 {@code DynamicMessage} 还是别的东西。把这一层留出来，业务扩展的编译依赖
 * 就只剩这一个接口；将来换协议实现（例如改成静态生成的 protobuf 类）时，
 * 扩展代码不需要改。
 *
 * <h2>三个必须知道的行为</h2>
 * <ul>
 *   <li><b>{@code getXxx} 在字段不存在时抛 {@link NullPointerException}</b>
 *       （消息里是 {@code Key NOT Exist! key=...}），而不是返回默认值。
 *       这是有意的：协议字段拼错（{@code userId} 写成 {@code userid}）如果静默返回 0/空串，
 *       会变成"功能不对但不报错"，比直接失败难查得多。</li>
 *   <li><b>{@code hasValue} 受描述符约束</b>：{@code hasValue} 走 protobuf 的 {@code hasField}，
 *       而 repeated 字段在 protobuf 里<b>不允许</b> {@code hasField}（会抛
 *       {@link IllegalArgumentException}）。需要"这个字段到底有没有内容"时用
 *       {@link #hasValueActually(String)} —— 它对 repeated 返回"有没有元素"，
 *       对字段名拼错返回 {@code false} 而不是抛异常。</li>
 *   <li><b>只有 protobuf 实现能序列化</b>：{@link HashMessage} 的
 *       {@code getSerializedSize} / {@code writeTo} 抛 {@link UnsupportedOperationException} ——
 *       它没有描述符，序列化不出字节。别把两种实现混着当"可发送的消息"用。</li>
 * </ul>
 *
 * <p>
 * 并发约定：本接口不承诺线程安全。{@code ProtobufMessage} 的可写实现内部持有
 * {@code DynamicMessage.Builder}，只应在一个线程里填字段。
 */
public interface Message {

    /**
     * 建一条与协议无关的消息（{@link HashMessage}）。
     * <p>
     * 它的用途是"在还没有描述符的时候先攒字段"（例如日志上下文），
     * 而不是当可发送的消息用 —— 见接口说明里第三条。
     */
    static Message create() {
        return new HashMessage();
    }

    /** 按字段名取值；不存在返回 {@code null}（不像 {@code getInt} 那样抛异常）。 */
    Object getValue(String key);

    /**
     * 字段是否存在（走 protobuf 的 {@code hasField}）。
     * <p>
     * 两条实测行为（protobuf 3.10.0）：proto3 的标量字段<b>显式写入默认值也不算存在</b>
     * （写 0 与没写不可区分）；repeated 字段则<b>直接抛</b> {@link IllegalArgumentException}
     * —— protobuf 规定 repeated 不能 {@code hasField}。
     * 需要"有没有内容"时用 {@link #hasValueActually}。
     */
    boolean hasValue(String key);

    /**
     * 字段是否<b>有内容</b>：repeated 返回"有没有元素"，标量返回"是否存在"，
     * 字段名拼错返回 {@code false} 而不是抛异常。
     * <p>
     * 与 {@link #hasValue(String)} 的差别只有两处：<b>repeated 字段不抛异常</b>、
     * <b>未知字段名不抛异常</b>。对普通标量两者结论相同（含"写默认值不算存在"）。
     * <p>
     * 实现方式是查"已设置字段表"（{@code getAllFields()}），而不是反射 protobuf 内部结构 ——
     * 后者在换 protobuf 版本时会在运行期炸，而编译器不会提醒。
     */
    boolean hasValueActually(String key);

    /** 按字段名写值。具体类型约束由实现决定（protobuf 实现会做类型与描述符校验）。 */
    void putValue(String key, Object value);

    /** 全部字段的键值视图。注意 protobuf 实现会包含"未设置"的字段（取默认值）。 */
    Set<Map.Entry<String, Object>> entrySet();

    /** 把另一条消息的字段逐个搬进来（覆盖同名键）。 */
    Message putAll(Message message);

    /** 序列化后的字节数。 */
    int getSerializedSize();

    /** 把序列化字节写进输出流。 */
    void writeTo(OutputStream output);

    // ---------------------------------------------------------------- getter

    boolean getBool(String key);

    byte getByte(String key);

    short getShort(String key);

    int getInt(String key);

    long getLong(String key);

    float getFloat(String key);

    double getDouble(String key);

    String getString(String key);

    Object[] getArray(String key);

    <T> T[] getArray(String key, Class<? extends T[]> clazz);

    <T> List<T> getList(String key);

    Message getMessage(String key);

    /** 取值并做未检查转换；类型由调用方保证。 */
    <T> T getCastedValue(String key);

    // ---------------------------------------------------------------- setter

    Message putBool(String key, boolean value);

    Message putBool(String key, Boolean value);

    Message putByte(String key, byte value);

    Message putByte(String key, Byte value);

    Message putShort(String key, short value);

    Message putShort(String key, Short value);

    Message putInt(String key, int value);

    Message putInt(String key, Integer value);

    Message putLong(String key, long value);

    Message putLong(String key, Long value);

    Message putFloat(String key, float value);

    Message putFloat(String key, Float value);

    Message putDouble(String key, double value);

    Message putDouble(String key, Double value);

    Message putString(String key, String value);

    /**
     * 写一个数组字段。
     * <p>
     * <b>是否拷贝由实现决定</b>：protobuf 实现会拷贝（之后改原数组不影响消息），
     * {@link HashMessage} 直接持有引用。依赖"改数组能同步到消息"的代码在换实现时会静默失效。
     */
    Message putArray(String key, Object[] value);

    Message putByteArray(String key, byte[] value);

    Message putIntArray(String key, int[] value);

    Message putLongArray(String key, long[] value);

    Message putFloatArray(String key, float[] value);

    Message putDoubleArray(String key, double[] value);

    /** 写一个列表字段；拷贝语义同上。 */
    Message putList(String key, List<?> value);

    /** 写一个嵌套消息字段；拷贝语义同上。 */
    Message putMessage(String key, Message value);
}
