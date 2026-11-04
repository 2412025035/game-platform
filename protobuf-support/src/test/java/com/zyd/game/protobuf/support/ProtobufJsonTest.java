package com.zyd.game.protobuf.support;

import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * JSON 载荷的验收：<b>打印器的三项配置本身就是线格式</b>，所以逐项锁住。
 *
 * <h2>为什么这三条不能省</h2>
 * JSON 载荷（{@code CmdPayloadFormat.JSON}）的字节会进帧体，而帧头的长度字段按字节数算：
 * <ul>
 *   <li>枚举打成名字而不是数字 → 业务侧按数字读会得到 0（默认值），且不报错；</li>
 *   <li>保留无意义空白 → 长度字段与实际字节数对不上；</li>
 *   <li>不打印默认值字段 → 对端读到"缺字段"，走缺省分支。</li>
 * </ul>
 * 这三条都不会抛异常，只会让两端读到不同的东西 —— 所以只能靠断言锁。
 */
public class ProtobufJsonTest {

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
    public void enumShouldBePrintedAsNumber() {
        String json = newOuter().putInt("kind", 1).toJsonString();
        assertTrue("枚举必须打成数字: " + json, json.contains("\"kind\":1"));
        assertFalse("枚举不能打成名字: " + json, json.contains("\"A\""));
    }

    @Test
    public void jsonShouldNotContainInsignificantWhitespace() {
        String json = newOuter().putInt("num", 1).putString("text", "a b").toJsonString();
        assertFalse("空白必须省略（长度字段按字节算）: " + json, json.contains(": "));
        assertFalse("空白必须省略: " + json, json.contains(", "));
        assertTrue("字符串内部的空格要保留: " + json, json.contains("a b"));
    }

    @Test
    public void defaultValuesShouldBePrinted() {
        String json = newOuter().toJsonString();
        assertTrue("默认值字段必须打印出来: " + json, json.contains("\"num\":0"));
        assertTrue("默认值字段必须打印出来: " + json, json.contains("\"kind\":0"));
    }

    /** JSON 往返：解析回来的字段值必须与原消息一致。 */
    @Test
    public void jsonShouldRoundTrip() {
        ProtobufMessage original = newOuter()
                .putInt("num", 7)
                .putString("text", "中文")
                .putInt("kind", 2)
                .putIntArray("nums", new int[]{1, 2});

        byte[] json = original.toJsonString().getBytes(StandardCharsets.UTF_8);
        ProtobufMessage parsed = ProtobufMessage.createFromJsonByteArray(ProtoFixture.OUTER_CLASS, json);

        assertEquals(7, parsed.getInt("num"));
        assertEquals("中文", parsed.getString("text"));
        assertEquals(2, parsed.getInt("kind"));
        assertEquals(2, parsed.getList("nums").size());
    }

    /** {@code convertToJsonStringThenWrite} 写出的字节必须与 {@code toJsonString} 的 UTF-8 完全一致。 */
    @Test
    public void jsonWriteToStreamShouldMatchToJsonString() {
        ProtobufMessage message = newOuter().putInt("num", 5);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        message.convertToJsonStringThenWrite(out);
        assertEquals(message.toJsonString(), new String(out.toByteArray(), StandardCharsets.UTF_8));
    }

    /** 非法 JSON 必须失败，并带上类型与片段（用于定位是哪条消息的哪个字段）。 */
    @Test
    public void malformedJsonShouldFailLoudly() {
        try {
            ProtobufMessage.createFromJsonString(ProtoFixture.OUTER_CLASS, "{not json");
            org.junit.Assert.fail("非法 JSON 必须抛异常");
        } catch (ProtobufException expected) {
            assertTrue("消息里要点名消息类型: " + expected.getMessage(),
                    expected.getMessage().contains(ProtoFixture.OUTER_CLASS));
        }
    }
}
