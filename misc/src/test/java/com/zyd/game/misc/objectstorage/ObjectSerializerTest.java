package com.zyd.game.misc.objectstorage;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/**
 * {@link ObjectSerializer} 的守卫：<b>存进去的东西必须能原样读回来</b>，且失败要指名原因。
 *
 * <h2>为什么值得测</h2>
 * 对象存储把「一个 Java 对象」变成数据库里的一段字节，而这段字节的<b>格式与类结构绑定</b>。
 * 一旦序列化/反序列化有一端不对，症状是「读出来是 null 或抛异常」，
 * 而调用方通常把它当成「没有这个 key」—— 数据看起来像丢了，实际是读坏了。
 *
 * <p>这个格式是<b>跨进程契约</b>：游戏服写、发布进程读（或反过来），两边必须同一份实现。
 * 所以本用例放在公共层，谁改了序列化都会先在这里红。
 *
 * <h2>敏感性（1:1）</h2>
 * <ul>
 *   <li>把 {@code deserialize} 里的空数组判断删掉 → {@link #nullAndEmptyAreNull()} 红；</li>
 *   <li>把 {@code serialize} 的 {@code null} 判断删掉 → 同上（会 NPE 而不是返回 null）。</li>
 * </ul>
 */
public class ObjectSerializerTest {

    /** 显式 serialVersionUID：存进对象存储的类必须这样写（见 ObjectSerializer 的兼容性红线）。 */
    private static final class Payload implements Serializable {

        private static final long serialVersionUID = 1L;

        private final String name;

        private final int value;

        private final List<String> tags;

        Payload(String name, int value, List<String> tags) {
            this.name = name;
            this.value = value;
            this.tags = tags;
        }
    }

    @Test
    public void roundTripsObject() {
        Payload payload = new Payload("张三", 42, new ArrayList<String>(List.of("a", "b")));
        byte[] bytes = ObjectSerializer.INSTANCE.serialize(payload);
        assertTrue("必须真的产生字节", bytes.length > 0);

        Object restored = ObjectSerializer.INSTANCE.deserialize(bytes);
        assertTrue("读回来必须是同一个类", restored instanceof Payload);
        Payload copy = (Payload) restored;
        assertEquals("字段必须原样", "张三", copy.name);
        assertEquals(42, copy.value);
        assertArrayEquals(new String[]{"a", "b"}, copy.tags.toArray());
    }

    @Test
    public void nullAndEmptyAreNull() {
        assertNull("null 不产生字节（列写 NULL）", ObjectSerializer.INSTANCE.serialize(null));
        assertNull("null 字节读回 null", ObjectSerializer.INSTANCE.deserialize(null));
        assertNull("空数组读回 null（不是空对象）", ObjectSerializer.INSTANCE.deserialize(new byte[0]));
    }

    @Test
    public void notSerializableFailsWithClassName() {
        try {
            ObjectSerializer.INSTANCE.serialize(new Object());
            fail("不可序列化的对象必须抛，而不是写进一段垃圾");
        } catch (IllegalStateException expected) {
            assertTrue("异常里要带类名，否则不知道是哪个对象要改：" + expected.getMessage(),
                    expected.getMessage().contains("java.lang.Object"));
        }
    }

    @Test
    public void corruptBytesFailLoudly() {
        try {
            ObjectSerializer.INSTANCE.deserialize(new byte[]{1, 2, 3, 4});
            fail("坏字节必须抛：静默返回 null 会被当成「没有这个 key」");
        } catch (IllegalStateException expected) {
            assertTrue("异常里要带字节数，便于判断是「空的」还是「截断的」：" + expected.getMessage(),
                    expected.getMessage().contains("bytes=4"));
        }
    }
}
