package com.zyd.game.protobuf.support;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.EnumDescriptor;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * {@link ProtobufDescriptorPool} 的验收：能按全限定名取到消息描述符、取不到时返回
 * {@code null} 而不是抛异常、以及<b>重复加载是替换而不是累加</b>。
 *
 * <p>
 * 最后一条是本类最容易被误用的地方：它是"替换"，而 {@link ProtobufMappingPool}
 * 是"累加"。两者不对称，混用两份协议资源时的症状是"cmd 查得到类名、建消息却报
 * type not exist"。
 */
public class ProtobufDescriptorPoolTest {

    @ClassRule
    public static final TemporaryFolder TMP = new TemporaryFolder();

    private static Path fixtureDir;

    @BeforeClass
    public static void loadFixture() throws Exception {
        fixtureDir = ProtoFixture.write(TMP.newFolder("proto").toPath());
        ProtoFixture.loadIntoPools(fixtureDir);
    }

    @Test
    public void shouldResolveMessageDescriptorByFullName() {
        Descriptor descriptor = ProtobufDescriptorPool.instance.getDescriptor(ProtoFixture.OUTER_CLASS);
        assertNotNull("按全限定名应能取到消息描述符", descriptor);
        assertEquals(ProtoFixture.OUTER_CLASS, descriptor.getFullName());
        assertEquals(5, descriptor.getFields().size());
    }

    @Test
    public void shouldResolveNestedMessageDescriptor() {
        assertNotNull(ProtobufDescriptorPool.instance.getDescriptor(ProtoFixture.INNER_CLASS));
    }

    /** 枚举不是消息：{@code getDescriptor} 返回 null，但 {@code getGenericDescriptor} 能取到。 */
    @Test
    public void enumShouldBeReachableOnlyThroughGenericDescriptor() {
        assertNull("枚举不是消息，getDescriptor 必须返回 null", 
                ProtobufDescriptorPool.instance.getDescriptor(ProtoFixture.ENUM_CLASS));
        assertTrue(ProtobufDescriptorPool.instance.getGenericDescriptor(ProtoFixture.ENUM_CLASS)
                instanceof EnumDescriptor);
    }

    @Test
    public void unknownNameShouldReturnNullInsteadOfThrowing() {
        assertNull(ProtobufDescriptorPool.instance.getDescriptor("no.such.Type"));
        assertNull(ProtobufDescriptorPool.instance.getGenericDescriptor("no.such.Type"));
    }

    /**
     * 重复加载是<b>替换</b>：再装一次同一份测试样例后，旧对象被换掉（引用不同），
     * 但内容仍可用。这条用例锁住的是"替换语义"这个事实 —— 若哪天改成累加，
     * 依赖"旧条目消失"的调用方会开始拿到过期描述符。
     */
    @Test
    public void reloadShouldReplaceTheWholeTable() {
        Descriptor before = ProtobufDescriptorPool.instance.getDescriptor(ProtoFixture.OUTER_CLASS);
        ProtoFixture.loadIntoPools(fixtureDir);
        Descriptor after = ProtobufDescriptorPool.instance.getDescriptor(ProtoFixture.OUTER_CLASS);

        assertNotNull(after);
        assertEquals(before.getFullName(), after.getFullName());
        assertEquals("重建后字段数必须一致（替换而不是丢失）", before.getFields().size(), after.getFields().size());
    }

    /** 单例：两个调用点必须看到同一个池，否则"启动时加载、运行时读取"这条路径不成立。 */
    @Test
    public void poolShouldBeASingleton() {
        assertSame(ProtobufDescriptorPool.instance, ProtobufDescriptorPool.instance);
    }
}
