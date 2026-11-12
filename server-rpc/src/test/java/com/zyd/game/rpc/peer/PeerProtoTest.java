package com.zyd.game.rpc.peer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import com.google.protobuf.Descriptors;

/**
 * 通用互调协议的<b>冻结守卫</b>：服务名、方法名、字段号、状态枚举值。
 *
 * <p><b>为什么冻结</b>：字段号是线格式的一部分 —— 滚动重启期间新旧版本会并存，改号等于改协议，
 * 而两侧都「看起来正常」（症状是「某个字段永远是默认值」，不报错）。三处
 * （{@code peer.proto} / {@code peer.ds} / 这里的常量）必须一起改，才叫「有意变更」。
 * 这条用例红的时候，先看是不是只改了其中一处。
 *
 * <p><b>它同时也是「.ds 过期」的探测器</b>：改了 {@code .proto} 但忘了重新生成 {@code .ds} 时，
 * 编译与运行都不报错；{@link PeerProto#field} 找不到字段才抛。
 */
public class PeerProtoTest {

    @Test
    public void fileShouldBeLoadableFromClasspath() {
        assertNotNull(PeerProto.file());
        assertEquals("peer.proto", PeerProto.file().getName());
        assertEquals("zyd.rpc.peer.v1", PeerProto.file().getPackage());
    }

    @Test
    public void shouldFreezeServiceAndMethodNames() {
        assertEquals("zyd.rpc.peer.v1.PeerCallService", PeerMethods.SERVICE_NAME);
        Descriptors.ServiceDescriptor service = PeerProto.file().findServiceByName("PeerCallService");
        assertNotNull("peer.ds 里必须有这个 service（.ds 与代码不一致）", service);
        assertEquals(PeerMethods.SERVICE_NAME, service.getFullName());
        assertEquals(1, service.getMethods().size());
        assertEquals("Call", service.getMethods().get(0).getName());
        assertEquals(PeerMethods.SERVICE_NAME + "/Call", PeerMethods.CALL.getFullMethodName());
    }

    @Test
    public void shouldFreezeRequestFieldNumbers() {
        assertEquals(List.of("operation=1", "context=2", "payload=3"),
                fieldNumbers(PeerProto.callRequest()));
    }

    @Test
    public void shouldFreezeReplyFieldNumbersAndStatuses() {
        Descriptors.Descriptor reply = PeerProto.callReply();

        assertEquals(List.of("status=1", "reason=2", "payload=3", "message=4", "context=5"),
                fieldNumbers(reply));
        assertEquals(List.of("OK", "REJECTED", "UNSUPPORTED", "INVALID_ARGUMENT", "FAILED"),
                enumNames(reply));
    }

    @Test
    public void missingFieldShouldFailLoudly() {
        try {
            PeerProto.field(PeerProto.callRequest(), "no_such_field");
            fail("描述符里没有的字段必须抛（否则症状是「字段永远是默认值」）");
        } catch (IllegalStateException expected) {
            assertTrue("消息要提示可能是 .ds 过期，实际：" + expected.getMessage(),
                    expected.getMessage().contains("没重新生成") && expected.getMessage().contains("payload=3"));
        }
    }

    private static List<String> fieldNumbers(Descriptors.Descriptor descriptor) {
        List<String> fields = new ArrayList<>();
        for (Descriptors.FieldDescriptor field : descriptor.getFields()) {
            fields.add(field.getName() + "=" + field.getNumber());
        }
        return fields;
    }

    private static List<String> enumNames(Descriptors.Descriptor descriptor) {
        List<String> names = new ArrayList<>();
        for (Descriptors.EnumValueDescriptor value
                : PeerProto.field(descriptor, "status").getEnumType().getValues()) {
            names.add(value.getName());
        }
        return names;
    }
}
