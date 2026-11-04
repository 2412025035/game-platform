package com.zyd.game.actor.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link ActorKey} 的编码/解码契约：{@code module:type:id} 必须<b>严格互逆</b>，
 * 且非法输入必须被拒绝（而不是解析出一个"看起来像"的 key）。
 *
 * <h2>为什么必须有这一组用例</h2>
 * {@code encode()} 产出的字符串是<b>跨模块的字符串契约</b>：它是 {@code mailboxMap} 的键、
 * 是日志里定位 actor 的唯一线索、也是 {@code ActorManager} 反查"这个 actorId 属于哪个模块"的依据
 * （{@code resolveMailboxConfig} 会先 {@code decode} 再取 module）。
 * 之前它只有间接覆盖（路由/卸载用例里顺带用了 {@code of}），于是三件事没有被断言过：
 * <ul>
 *   <li><b>互逆</b>：{@code decode(encode(key))} 必须等于原 key —— 否则同一个 actor 会落到两个邮箱；</li>
 *   <li><b>非法输入</b>：多一个分隔符、少一段、id 非数字都必须返回 {@code null}，
 *       而不是"尽力猜一个"（猜错的后果是路由到别的模块）；</li>
 *   <li><b>构造期拒绝</b>：{@code of} 必须拒绝含分隔符的 module/type，这是"互逆"成立的前提。</li>
 * </ul>
 *
 * <h2>并发约定</h2>
 * {@link ActorKey} 是不可变值对象；本类无共享可变状态，JUnit 默认单线程。
 */
public class ActorKeyTest {

    @Test
    public void encodeUsesColonSeparatedSegments() {
        assertEquals("编码格式是跨模块的字符串契约，不能改",
                "sworn:user:42", ActorKey.of("sworn", "user", 42L).encode());
    }

    @Test
    public void decodeRoundTripsEncodedKey() {
        ActorKey key = ActorKey.of("sworn", "team", 17_000_451L);
        ActorKey decoded = ActorKey.decode(key.encode());
        assertEquals("decode(encode(key)) 必须等于原 key —— 否则同一个 actor 会落到两个邮箱", key, decoded);
        assertEquals("互逆还要求 hashCode 一致（map 键语义）", key.hashCode(), decoded.hashCode());
    }

    @Test
    public void toStringEqualsEncode() {
        ActorKey key = ActorKey.of("m", "t", 7L);
        assertEquals("日志里打印的就是 encode()，两者不能分叉", key.encode(), key.toString());
    }

    @Test
    public void rejectsNullAndBlankSegments() {
        Throws.assertThrows("module 为 null", IllegalArgumentException.class,
                () -> ActorKey.of(null, "t", 1L));
        Throws.assertThrows("module 为空白", IllegalArgumentException.class,
                () -> ActorKey.of("  ", "t", 1L));
        Throws.assertThrows("type 为 null", IllegalArgumentException.class,
                () -> ActorKey.of("m", null, 1L));
        Throws.assertThrows("type 为空串", IllegalArgumentException.class,
                () -> ActorKey.of("m", "", 1L));
    }

    @Test
    public void rejectsSeparatorInsideSegments() {
        Throws.assertThrows("module 含分隔符会让 decode 拆错段", IllegalArgumentException.class,
                () -> ActorKey.of("a:b", "t", 1L));
        Throws.assertThrows("type 含分隔符同理", IllegalArgumentException.class,
                () -> ActorKey.of("m", "t:x", 1L));
    }

    @Test
    public void decodeReturnsNullForMalformedInput() {
        assertNull("null 输入", ActorKey.decode(null));
        assertNull("空串", ActorKey.decode(""));
        assertNull("只有一段", ActorKey.decode("module"));
        assertNull("两段（缺 id）", ActorKey.decode("module:type"));
        assertNull("空 module", ActorKey.decode(":type:1"));
        assertNull("空 type", ActorKey.decode("module::1"));
        assertNull("四段（多一个分隔符）", ActorKey.decode("module:type:1:extra"));
        assertNull("id 不是数字", ActorKey.decode("module:type:abc"));
    }

    @Test
    public void negativeIdIsPreserved() {
        // 框架不校验 id 的正负（业务主键可能是有符号数），这条用例把"当前行为"钉住：
        // 若将来要收紧成"必须为正"，改这里 + of() 的校验，而不是让它悄悄变。
        ActorKey key = ActorKey.of("m", "t", -1L);
        assertEquals("m:t:-1", key.encode());
        assertEquals(key, ActorKey.decode("m:t:-1"));
    }

    @Test
    public void equalityCoversAllThreeSegments() {
        ActorKey base = ActorKey.of("m", "t", 1L);
        assertNotEquals("module 不同就不是同一个 actor", base, ActorKey.of("m2", "t", 1L));
        assertNotEquals("type 不同就不是同一个 actor", base, ActorKey.of("m", "t2", 1L));
        assertNotEquals("id 不同就不是同一个 actor", base, ActorKey.of("m", "t", 2L));
        assertEquals(base, ActorKey.of("m", "t", 1L));
        assertTrue("同一个 key 的 hashCode 必须稳定", base.hashCode() == ActorKey.of("m", "t", 1L).hashCode());
    }
}
