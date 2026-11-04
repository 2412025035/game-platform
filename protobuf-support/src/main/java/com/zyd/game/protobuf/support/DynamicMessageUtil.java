package com.zyd.game.protobuf.support;

import com.google.protobuf.Descriptors.EnumValueDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor.JavaType;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.MessageOrBuilder;

import java.lang.reflect.Array;
import java.util.AbstractMap.SimpleImmutableEntry;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Set;

/**
 * 在"字段名"与 protobuf 描述符之间做转换的唯一实现点。
 *
 * <h2>为什么把这三件事集中在一处</h2>
 * 读字段、写字段、判断字段是否存在，三者必须用<b>同一套</b>类型映射规则，
 * 否则会出现"写进去能读出来、但序列化后对端读不到"这种最难查的不一致
 * （典型来源：枚举写的是数字还是 {@code EnumValueDescriptor}、嵌套消息写的是
 * {@code DynamicMessage} 还是我们的包装类）。这里把规则写成一处。
 *
 * <h2>三条类型映射规则（改动即改协议行为）</h2>
 * <ul>
 *   <li><b>枚举</b>：读出 {@code int}（编号），写入接受 {@link Number} 并按编号查值。
 *       编号在描述符里不存在时抛异常，而不是写一个"未知值"—— 后者会让对端读到一个
 *       它不认识的枚举，而错误现场在发送方，不在接收方；</li>
 *   <li><b>嵌套消息</b>：读出的是<b>只读</b>包装（改不了），写入接受
 *       {@link DynamicMessage} / {@link ProtobufMessage} / 任意 {@link Message}
 *       （后两者会被转成 {@code DynamicMessage} 快照，也就是写入时拷贝）；</li>
 *   <li><b>repeated</b>：写入接受 {@link List} 或任意数组，内部统一转成 {@code List}。</li>
 * </ul>
 *
 * <h2>为什么 {@code hasValueActually} 不再反射 protobuf 内部结构</h2>
 * 旧实现用反射去读 {@code DynamicMessage} 的私有 {@code fields} 字段，那是
 * {@code --add-opens} 才能过的做法，protobuf 换一个版本（内部类名或层级一变）
 * 就会在运行期抛异常，而编译器与用例都不会提醒。这里改用公开的
 * {@code getAllFields()}：它返回的就是"实际被设置过的字段"，语义与旧实现一致。
 *
 * <p>
 * 并发约定：全部是静态无状态方法，但入参 {@code MessageOrBuilder}（尤其是 Builder）
 * 有内部状态，调用方负责单线程使用。
 */
final class DynamicMessageUtil {

    private DynamicMessageUtil() {
    }

    /**
     * 把消息的全部字段摊成键值视图。
     * <p>
     * <b>包含未设置的字段</b>（取 proto3 默认值），因为 {@code putAll} 依赖"字段集合完整"
     * 才能把上行字段整体搬到下行消息上。顺序按描述符声明顺序（{@link LinkedHashSet}），
     * 便于日志与排障复现。
     */
    static Set<Entry<String, Object>> entrySet(MessageOrBuilder msgOrBuilder) {
        Set<Entry<String, Object>> result = new LinkedHashSet<>();
        for (FieldDescriptor fieldDescriptor : msgOrBuilder.getDescriptorForType().getFields()) {
            result.add(new SimpleImmutableEntry<>(fieldDescriptor.getName(),
                    getField(msgOrBuilder, fieldDescriptor)));
        }
        return result;
    }

    /** 按字段名取值（类型映射见类说明）。字段不存在抛 {@link IllegalArgumentException}。 */
    static Object getField(MessageOrBuilder msgOrBuilder, String key) {
        return getField(msgOrBuilder, fieldDescriptorOf(msgOrBuilder, key));
    }

    private static Object getField(MessageOrBuilder msgOrBuilder, FieldDescriptor fieldDescriptor) {
        Object result = msgOrBuilder.getField(fieldDescriptor);
        if (fieldDescriptor.getJavaType() == JavaType.MESSAGE) {
            if (fieldDescriptor.isRepeated()) {
                List<?> resultList = (List<?>) result;
                if (resultList.isEmpty()) {
                    return resultList;
                }
                List<ReadOnlyProtobufMessage> newResultList = new ArrayList<>(resultList.size());
                for (Object obj : resultList) {
                    newResultList.add(new ReadOnlyProtobufMessage((DynamicMessage) obj));
                }
                return newResultList;
            }
            return new ReadOnlyProtobufMessage((DynamicMessage) result);
        } else if (fieldDescriptor.getJavaType() == JavaType.ENUM) {
            return ((EnumValueDescriptor) result).getNumber();
        }
        return result;
    }

    /**
     * 字段是否存在（走 protobuf 的 {@code hasField}）。
     * <p>
     * 注意 proto3 的隐式存在性：普通标量字段即使没赋值也会返回 {@code true}，
     * repeated 字段则会直接抛 {@link IllegalArgumentException}（protobuf 的规定）。
     * 需要"是否真的传输过"时用 {@link #hasFieldQuietly}。
     */
    static boolean hasField(MessageOrBuilder msgOrBuilder, String key) {
        return msgOrBuilder.hasField(fieldDescriptorOf(msgOrBuilder, key));
    }

    /**
     * 字段是否有内容，<b>且不因 repeated 或字段名不存在而抛异常</b>。
     * <p>
     * 实现是 {@code getAllFields().containsKey(...)}：这是 protobuf 公开 API 里
     * 唯一能在 repeated 字段上安全调用、又能对未知字段名返回 false 的方式。
     * <p>
     * 实测边界（protobuf 3.10.0）：对 proto3 的普通标量，它与 {@code hasField} 结论相同 ——
     * 包括"显式写入默认值（如 int32 写 0）不算存在"这条。
     */
    static boolean hasFieldQuietly(MessageOrBuilder msgOrBuilder, String key) {
        FieldDescriptor fieldDescriptor = msgOrBuilder.getDescriptorForType().findFieldByName(key);
        if (fieldDescriptor == null) {
            return false;
        }
        return msgOrBuilder.getAllFields().containsKey(fieldDescriptor);
    }

    /**
     * 按字段名写值（类型映射与拷贝语义见类说明）。
     *
     * @throws ProtobufException 值类型与描述符不匹配、或枚举编号不存在
     */
    static void setField(DynamicMessage.Builder builder, String key, Object value) {
        Objects.requireNonNull(value, "Value can't be null!");
        FieldDescriptor fieldDescriptor = fieldDescriptorOf(builder, key);
        try {
            builder.setField(fieldDescriptor, preprocessValue(fieldDescriptor, value));
        } catch (ProtobufException e) {
            throw e;
        } catch (Throwable t) {
            // 把"哪个字段、哪个消息类型"补进消息里：protobuf 自己的报错只说类型不匹配，
            // 而调用方看到的是业务字段名，两边的词对不上就很难定位。
            throw new ProtobufException(String.format("Set field to \"%s\" in message(%s) error!", key,
                    builder.getDescriptorForType().getFullName()), t);
        }
    }

    private static FieldDescriptor fieldDescriptorOf(MessageOrBuilder msgOrBuilder, String key) {
        FieldDescriptor fieldDescriptor = msgOrBuilder.getDescriptorForType().findFieldByName(key);
        if (fieldDescriptor == null) {
            throw new IllegalArgumentException(String.format(
                    "Message does not contain field(%s) in message(%s)!", key,
                    msgOrBuilder.getDescriptorForType().getFullName()));
        }
        return fieldDescriptor;
    }

    private static Object preprocessValue(FieldDescriptor fieldDescriptor, Object value) {
        if (!fieldDescriptor.isRepeated()) {
            return preprocessObject(fieldDescriptor, value);
        }
        if (value instanceof List) {
            List<?> list = (List<?>) value;
            List<Object> newList = new ArrayList<>(list.size());
            for (Object element : list) {
                newList.add(preprocessObject(fieldDescriptor, element));
            }
            return newList;
        }
        if (value.getClass().isArray()) {
            int length = Array.getLength(value);
            List<Object> newList = new ArrayList<>(length);
            for (int i = 0; i < length; i++) {
                newList.add(preprocessObject(fieldDescriptor, Array.get(value, i)));
            }
            return newList;
        }
        throw new IllegalArgumentException("Value's type should be an instance of List or be an Array!");
    }

    private static Object preprocessObject(FieldDescriptor fieldDescriptor, Object object) {
        if (fieldDescriptor.getJavaType() == JavaType.MESSAGE) {
            if (object instanceof DynamicMessage) {
                return object;
            }
            if (object instanceof ProtobufMessage) {
                return ((ProtobufMessage) object).toDynamicMessage();
            }
            if (object instanceof Message) {
                DynamicMessage.Builder builder = DynamicMessage.newBuilder(fieldDescriptor.getMessageType());
                for (Entry<String, Object> e : ((Message) object).entrySet()) {
                    setField(builder, e.getKey(), e.getValue());
                }
                return builder.build();
            }
            throw new IllegalArgumentException(
                    "Object's type should be an instance of ProtobufMessage or DynamicMessage!");
        }
        if (fieldDescriptor.getJavaType() == JavaType.ENUM) {
            if (!(object instanceof Number)) {
                throw new IllegalArgumentException("Object's type should be an instance of Number!");
            }
            int number = ((Number) object).intValue();
            EnumValueDescriptor enumValueDescriptor = fieldDescriptor.getEnumType().findValueByNumber(number);
            if (enumValueDescriptor == null) {
                throw new ProtobufException(String.format(
                        "Enum %s has no value with number %s (field %s)", fieldDescriptor.getEnumType().getFullName(),
                        number, fieldDescriptor.getName()));
            }
            return enumValueDescriptor;
        }
        return object;
    }
}
