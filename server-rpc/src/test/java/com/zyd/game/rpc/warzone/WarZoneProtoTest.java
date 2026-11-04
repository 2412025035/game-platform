package com.zyd.game.rpc.warzone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import com.google.protobuf.Descriptors;

/**
 * 协议描述符的<b>冻结守卫</b>：字段号、枚举名、服务名与方法名一旦发布就不能变。
 *
 * <p><b>为什么这条最重要</b>：{@code .proto} 与 {@code .ds} 是两份文件。改了 {@code .proto}
 * 忘了重新生成 {@code .ds} 时，编译不报错、代码也不报错 —— 症状是「某个字段永远是默认值」，
 * 运行期表现为「跨周期查不到」或「摘要对不上」。这里把字段号写死成断言，让漂移在构建期就红。
 *
 * <p>改协议时正确做法：改 {@code .proto} → 按 README 重新生成 {@code .ds} → 同步改本用例。
 * 三处一起改才叫「有意变更」；只改一处就是缺陷。
 */
public class WarZoneProtoTest {

    @Test
    public void fileShouldBeLoadableFromClasspath() {
        assertNotNull(WarZoneProto.file());
        assertEquals("warzone.proto", WarZoneProto.file().getName());
        assertEquals("zyd.rpc.warzone.v1", WarZoneProto.file().getPackage());
    }

    @Test
    public void fieldNumbersShouldBeFrozen() {
        assertEquals(List.of("purpose=1", "period_key=2", "group_index=3", "zone_id=4", "resource_id=5"),
                fieldNumbers(WarZoneProto.warZone()));
        assertEquals(List.of("purpose=1", "period_key=2", "snapshot_version=3", "directory_version=4",
                "rule_version=5", "effective_from_ms=6", "effective_to_ms=7", "war_zone=8", "digest=9"),
                fieldNumbers(WarZoneProto.snapshot()));
        assertEquals(List.of("purpose=1", "at_ms=2", "snapshot_version=3", "latest=4"),
                fieldNumbers(WarZoneProto.getSnapshotRequest()));
        assertEquals(List.of("status=1", "snapshot=2", "message=3"),
                fieldNumbers(WarZoneProto.getSnapshotResponse()));
        assertEquals(List.of("purpose=1", "at_ms=2", "zone_id=3"), fieldNumbers(WarZoneProto.routeRequest()));
        assertEquals(List.of("status=1", "snapshot_version=2", "war_zone=3", "message=4"),
                fieldNumbers(WarZoneProto.routeResponse()));
        assertEquals(List.of("purpose=1", "snapshot=2", "effective_from_ms=3", "effective_to_ms=4",
                "expected_revision=5", "operator=6", "basis_ms=7", "force=8"),
                fieldNumbers(WarZoneProto.publishRequest()));
        assertEquals(List.of("published=1", "revision=2", "snapshot_version=3", "reason=4"),
                fieldNumbers(WarZoneProto.publishResponse()));
    }

    @Test
    public void statusEnumsShouldContainTheNamesTheCodeUses() {
        assertEquals(List.of("OK", "NOT_PUBLISHED", "VERSION_NOT_FOUND"),
                enumNames(WarZoneProto.getSnapshotResponse()));
        assertEquals(List.of("OK", "NOT_PUBLISHED", "EXCLUDED"), enumNames(WarZoneProto.routeResponse()));
    }

    @Test
    public void servicesShouldMatchTheMethodConstants() {
        Descriptors.ServiceDescriptor query = WarZoneProto.file().findServiceByName("WarZoneQueryService");
        assertNotNull("warzone.ds 里没有 service WarZoneQueryService", query);
        assertEquals(WarZoneMethods.QUERY_SERVICE_NAME, query.getFullName());
        List<String> queryMethods = new ArrayList<>();
        for (Descriptors.MethodDescriptor method : query.getMethods()) {
            assertTrue("只支持 unary", !method.isClientStreaming() && !method.isServerStreaming());
            queryMethods.add(method.getName());
        }
        assertEquals(List.of("GetWarZoneSnapshot", "ListWarZoneSnapshots", "GetWarZoneRevision", "WarZoneRoute"),
                queryMethods);

        Descriptors.ServiceDescriptor publish = WarZoneProto.file().findServiceByName("WarZonePublishService");
        assertNotNull("warzone.ds 里没有 service WarZonePublishService", publish);
        assertEquals(WarZoneMethods.PUBLISH_SERVICE_NAME, publish.getFullName());
        assertEquals(1, publish.getMethods().size());
        assertEquals("PublishWarZone", publish.getMethods().get(0).getName());

        assertEquals(WarZoneMethods.QUERY_SERVICE_NAME + "/GetWarZoneSnapshot",
                WarZoneMethods.GET_SNAPSHOT.getFullMethodName());
        assertEquals(WarZoneMethods.QUERY_SERVICE_NAME + "/ListWarZoneSnapshots",
                WarZoneMethods.LIST_SNAPSHOTS.getFullMethodName());
        assertEquals(WarZoneMethods.QUERY_SERVICE_NAME + "/GetWarZoneRevision",
                WarZoneMethods.GET_REVISION.getFullMethodName());
        assertEquals(WarZoneMethods.QUERY_SERVICE_NAME + "/WarZoneRoute",
                WarZoneMethods.ROUTE.getFullMethodName());
        assertEquals(WarZoneMethods.PUBLISH_SERVICE_NAME + "/PublishWarZone",
                WarZoneMethods.PUBLISH.getFullMethodName());
    }

    @Test
    public void missingFieldShouldFailLoudly() {
        try {
            WarZoneProto.field(WarZoneProto.snapshot(), "no_such_field");
            fail("描述符里没有的字段必须抛（否则症状是「字段永远是默认值」）");
        } catch (IllegalStateException expected) {
            assertTrue("消息要提示可能是 .ds 过期，实际：" + expected.getMessage(),
                    expected.getMessage().contains("没重新生成") && expected.getMessage().contains("digest=9"));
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
                : WarZoneProto.field(descriptor, "status").getEnumType().getValues()) {
            names.add(value.getName());
        }
        return names;
    }
}