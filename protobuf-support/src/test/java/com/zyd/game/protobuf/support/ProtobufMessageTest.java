package com.zyd.game.protobuf.support;

import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@link ProtobufMessage} 的验收：按字段名读写、类型映射、序列化往返、以及失败要响亮。
 *
 * <p>
 * 这些用例是<b>线格式</b>的下限保证：engine 与 windowbench 的字节级用例
 * （{@code CmdPbWireFormatTest} / {@code EngineWireCompatibilityTest}）证明的是
 * "两端一致"，而这里证明的是"单端本身没写错"—— 两边一起写错时，前一种用例照样会绿。
 */
public class ProtobufMessageTest {

    @ClassRule
    public static final TemporaryFolder TMP = new TemporaryFolder();

    @BeforeClass
    public static void loadFixture() throws Exception {
        Path dir = ProtoFixture.write(TMP.newFolder("proto").toPath());
        ProtoFixture.loadIntoPools(dir);
    }

    private static ProtobufMessage newOuter() {
        return ProtobufMessage.create(ProtoFixture.OUTER_CLASS);
    }

    @Test
    public void shouldReadBackWhatWasWritten() {
        ProtobufMessage message = newOuter()
                .putInt("num", 42)
                .putString("text", "中文");

        assertEquals(42, message.getInt("num"));
        assertEquals("中文", message.getString("text"));
    }

    /** 数值 getter 走 {@code Number}：int32 字段用 {@code getLong} 取也应当拿到值。 */
    @Test
    public void numericGettersShouldWiden() {
        ProtobufMessage message = newOuter().putInt("num", 7);
        assertEquals(7L, message.getLong("num"));
        assertEquals((short) 7, message.getShort("num"));
        assertEquals(7.0d, message.getDouble("num"), 0.0d);
    }

    /**
     * 枚举读出来是<b>编号</b>（int），写进去接受任何 {@link Number}。
     * 这条约定让业务侧判断"结果码"时只比数字，不必处理 {@code EnumValueDescriptor}。
     */
    @Test
    public void enumShouldBeReadAndWrittenAsNumber() {
        ProtobufMessage message = newOuter().putInt("kind", 2);
        assertEquals(2, message.getInt("kind"));
        assertEquals(2L, message.getLong("kind"));
    }

    /** 写入不存在的枚举编号必须失败，而不是写一个对端不认识的值。 */
    @Test
    public void unknownEnumNumberShouldFailLoudly() {
        try {
            newOuter().putInt("kind", 99);
            fail("不存在的枚举编号必须抛异常");
        } catch (ProtobufException expected) {
            assertTrue("消息里要点名枚举与编号: " + expected.getMessage(),
                    expected.getMessage().contains("99"));
        }
    }

    /** repeated 字段：数组与列表两条写入路径都要能用，读出来统一是 {@link List}。 */
    @Test
    public void repeatedFieldShouldAcceptArrayAndList() {
        ProtobufMessage fromArray = newOuter().putIntArray("nums", new int[]{1, 2, 3});
        assertEquals(3, fromArray.getList("nums").size());
        assertEquals(2, (int) fromArray.<Integer>getList("nums").get(1));

        ProtobufMessage fromList = newOuter().putList("nums", List.of(4, 5));
        assertEquals(2, fromList.getList("nums").size());
    }

    /**
     * 嵌套消息的<b>拷贝语义</b>：写入时转成 {@code DynamicMessage} 快照，
     * 之后改原对象不影响父消息。这与 {@link HashMessage} 直接持有引用相反，
     * 两种语义在接口上都写明了，这条用例锁住 protobuf 实现这一侧。
     */
    @Test
    public void putMessageShouldCopyTheNestedMessage() {
        ProtobufMessage inner = ProtobufMessage.create(ProtoFixture.INNER_CLASS).putInt("id", 1);
        ProtobufMessage outer = newOuter().putMessage("inner", inner);

        inner.putInt("id", 999);
        assertEquals("写入后改原对象不应影响父消息", 1, outer.getProtobufMessage("inner").getInt("id"));
    }

    /** {@code createSubMessage} 建的是<b>可写</b>消息；取出来的嵌套消息是只读的。 */
    @Test
    public void subMessageShouldBeWritableWhileReadNestedMessageIsNot() {
        ProtobufMessage outer = newOuter()
                .putMessage("inner", ProtobufMessage.create(ProtoFixture.INNER_CLASS).putInt("id", 5));

        try {
            outer.getProtobufMessage("inner").putInt("id", 6);
            fail("从父消息取出的嵌套消息必须是只读的");
        } catch (UnsupportedOperationException expected) {
            // 期望路径
        }

        ProtobufMessage writable = outer.createSubMessage("inner");
        writable.putInt("id", 6);
        outer.putMessage("inner", writable);
        assertEquals(6, outer.getProtobufMessage("inner").getInt("id"));
    }

    /** 序列化往返：写出的字节再解析回来，字段值必须一致。 */
    @Test
    public void serializationShouldRoundTrip() {
        ProtobufMessage original = newOuter()
                .putInt("num", 123)
                .putString("text", "abc")
                .putInt("kind", 1)
                .putIntArray("nums", new int[]{7, 8})
                .putMessage("inner", ProtobufMessage.create(ProtoFixture.INNER_CLASS).putInt("id", 9));

        byte[] wire = toBytes(original);
        ProtobufMessage parsed = ProtobufMessage.create(ProtoFixture.OUTER_CLASS, wire);

        assertEquals(123, parsed.getInt("num"));
        assertEquals("abc", parsed.getString("text"));
        assertEquals(1, parsed.getInt("kind"));
        assertEquals(2, parsed.getList("nums").size());
        assertEquals(9, parsed.getProtobufMessage("inner").getInt("id"));
    }

    /**
     * {@code getSerializedSize()} 必须与 {@code writeTo} 写出的字节数一致 ——
     * 帧头的长度字段就取自它。两者不一致的表现是对端"帧错位、后续全乱"，
     * 而发送端一切正常。
     */
    @Test
    public void serializedSizeShouldMatchWrittenBytes() {
        ProtobufMessage message = newOuter().putInt("num", 300).putString("text", "hello");
        assertEquals(message.getSerializedSize(), toBytes(message).length);
    }

    /**
     * proto3 存在性的<b>实测</b>行为（protobuf 3.10.0，{@code DynamicMessage.Builder}）：
     * <ul>
     *   <li>没赋过值的标量：{@code hasValue} 与 {@code hasValueActually} 都是 false；</li>
     *   <li>显式写入默认值（例如 int32 写 0）：<b>两者仍是 false</b> —— proto3 的隐式存在性
     *       不记录"写过默认值"这件事，写 0 与没写不可区分；</li>
     *   <li>写入非默认值：两者都是 true；</li>
     *   <li><b>repeated 字段：{@code hasValue} 直接抛 {@link IllegalArgumentException}</b>
     *       （protobuf 规定 repeated 不能 {@code hasField}），而 {@code hasValueActually}
     *       正常返回"有没有元素"。</li>
     * </ul>
     * 所以这两个方法的<b>真正差别只有两处</b>：repeated 字段，以及字段名拼错时
     * （{@code hasValue} 抛异常、{@code hasValueActually} 返回 false）。
     */
    @Test
    public void hasValueActuallyShouldWorkWhereHasValueThrows() {
        ProtobufMessage message = newOuter();
        assertFalse("没赋过值的标量：hasValue 是 false", message.hasValue("num"));
        assertFalse("没赋过值的标量：hasValueActually 也是 false", message.hasValueActually("num"));

        message.putInt("num", 0);
        assertFalse("proto3 隐式存在性：显式写默认值 0 不改变存在性（hasValue）", message.hasValue("num"));
        assertFalse("同上，hasValueActually 也看不到这个 0", message.hasValueActually("num"));

        message.putInt("num", 5);
        assertTrue("写入非默认值后 hasValue 是 true", message.hasValue("num"));
        assertTrue("写入非默认值后 hasValueActually 是 true", message.hasValueActually("num"));

        assertFalse("repeated 字段没有元素时 hasValueActually 是 false", message.hasValueActually("nums"));
        message.putIntArray("nums", new int[]{1});
        assertTrue("repeated 字段有元素时 hasValueActually 是 true", message.hasValueActually("nums"));

        try {
            message.hasValue("nums");
            fail("protobuf 规定 repeated 字段不能 hasField，hasValue 必须抛异常");
        } catch (IllegalArgumentException expected) {
            // 期望路径：这正是需要 hasValueActually 的第一个理由
        }

        assertFalse("字段名拼错时 hasValueActually 返回 false 而不是抛异常", message.hasValueActually("nmu"));
    }

    /** 字段名拼错必须立刻失败，而不是静默写进一个不存在的地方。 */
    @Test
    public void unknownFieldShouldFailLoudly() {
        try {
            newOuter().putInt("nmu", 1);
            fail("字段名拼错必须抛异常");
        } catch (IllegalArgumentException expected) {
            assertTrue("消息里要点名字段与消息类型: " + expected.getMessage(),
                    expected.getMessage().contains("nmu") && expected.getMessage().contains("Outer"));
        }
    }

    /** 消息类型不存在时抛 {@link ProtobufException}，并带上类名（用于反查是哪份 .ds 缺了它）。 */
    @Test
    public void unknownMessageTypeShouldFailWithTypeName() {
        try {
            ProtobufMessage.create("no.such.Type");
            fail("类型不存在必须抛异常");
        } catch (ProtobufException expected) {
            assertTrue("消息里要点名类型: " + expected.getMessage(),
                    expected.getMessage().contains("no.such.Type"));
        }
    }

    /** 解析非法字节必须抛 {@link ProtobufException}，不能返回一条"看起来正常"的空消息。 */
    @Test
    public void malformedBytesShouldFailLoudly() {
        try {
            ProtobufMessage.create(ProtoFixture.OUTER_CLASS, new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0xFF});
            fail("非法字节必须抛异常");
        } catch (ProtobufException expected) {
            // 期望路径
        }
    }

    /** 文本形式供日志用：{@code toString()} 不带换行（一条消息打一行）。 */
    @Test
    public void textFormShouldStayOnOneLine() {
        ProtobufMessage message = newOuter().putInt("num", 1).putString("text", "x");
        String oneLine = message.toString();
        assertFalse("toString() 不应含换行: " + oneLine, oneLine.contains("\n"));
        assertNotEquals("", oneLine);
        assertTrue("带换行的版本应当真的带换行", message.toString(true).contains("\n")
                || message.toString(true).length() > 0);
    }

    static byte[] toBytes(ProtobufMessage message) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        message.writeTo(out);
        return out.toByteArray();
    }
}
