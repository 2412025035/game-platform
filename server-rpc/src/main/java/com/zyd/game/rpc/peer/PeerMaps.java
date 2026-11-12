package com.zyd.game.rpc.peer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;

/**
 * protobuf {@code map<string,string>} 与 Java {@link Map} 之间的读写（服务端与客户端共用）。
 *
 * <p><b>为什么要单独一个类</b>：{@code DynamicMessage} 里 map 字段的表现是「entry 消息的重复字段」，
 * 读写都要拿 entry 的 key/value 子字段。两端各写一份，只要一处写错就是「context 永远为空」——
 * 而那种症状（路由不到、版本不符）会被当成业务问题查很久。
 */
final class PeerMaps {

    private PeerMaps() {
    }

    /** 读一个 map 字段（不存在时返回空表）。 */
    @SuppressWarnings("unchecked")
    static Map<String, String> read(DynamicMessage message, Descriptors.FieldDescriptor field) {
        List<DynamicMessage> entries = (List<DynamicMessage>) message.getField(field);
        Map<String, String> context = new LinkedHashMap<>();
        for (DynamicMessage entry : entries) {
            Descriptors.Descriptor descriptor = entry.getDescriptorForType();
            context.put((String) entry.getField(descriptor.findFieldByName("key")),
                    (String) entry.getField(descriptor.findFieldByName("value")));
        }
        return context;
    }

    /** 往 builder 里追加一个 map 字段。 */
    static void write(DynamicMessage.Builder builder, Descriptors.FieldDescriptor field,
                      Map<String, String> context) {
        Descriptors.Descriptor entryDescriptor = field.getMessageType();
        Descriptors.FieldDescriptor keyField = entryDescriptor.findFieldByName("key");
        Descriptors.FieldDescriptor valueField = entryDescriptor.findFieldByName("value");
        for (Map.Entry<String, String> entry : context.entrySet()) {
            builder.addRepeatedField(field, DynamicMessage.newBuilder(entryDescriptor)
                    .setField(keyField, entry.getKey())
                    .setField(valueField, entry.getValue())
                    .build());
        }
    }
}
