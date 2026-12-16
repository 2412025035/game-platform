package com.zyd.game.base.util;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Locale;
import java.util.UUID;

import org.junit.Test;

/**
 * {@link Converts#to(String, Class)} 的转换口径。
 *
 * <h2>为什么值得测</h2>
 * 它是配置注入（连接池参数等）的最后一环，失效方式是安静的：转错了值不会报错，
 * 只会在运行期表现为「配了 200 却按默认值跑」。所以这里既测成功路径，
 * 也测<b>失败必须带目标类型</b>（否则排查时不知道是哪一个键）。
 */
public class ConvertsTest {

    @Test
    public void stringsPassThroughWithoutTrimming() {
        assertEquals(" a ", Converts.to(" a ", String.class));
        assertEquals(" a ", Converts.to(" a ", CharSequence.class));
        assertEquals(" a ", Converts.to(" a ", Object.class));
        assertNull(Converts.to(null, String.class));
    }

    @Test
    public void primitivesAndWrappers() {
        assertEquals(7, Converts.to(" 7 ", int.class));
        assertEquals(Integer.valueOf(7), Converts.to("7", Integer.class));
        assertEquals(7L, Converts.to("7", long.class));
        assertEquals((short) 7, Converts.to("7", short.class));
        assertEquals((byte) 7, Converts.to("7", byte.class));
        assertEquals(7.5d, (Double) Converts.to("7.5", double.class), 0d);
        assertEquals(7.5f, (Float) Converts.to("7.5", float.class), 0f);
        assertEquals(Boolean.TRUE, Converts.to("TRUE", boolean.class));
        assertEquals(Boolean.FALSE, Converts.to("off", Boolean.class));
        assertEquals(Boolean.TRUE, Converts.to("1", Boolean.class));
        assertEquals(Boolean.FALSE, Converts.to("0", Boolean.class));
        assertEquals('x', Converts.to("x", char.class));
    }

    @Test
    public void bigNumbers() {
        assertEquals(new BigDecimal("1.5"), Converts.to("1.5", BigDecimal.class));
        assertEquals(new BigInteger("123456789012345678901234567890"),
                Converts.to("123456789012345678901234567890", BigInteger.class));
    }

    @Test
    public void enumsAcceptExactAndCaseInsensitive() {
        assertEquals(Mode.FAST, Converts.to("FAST", Mode.class));
        assertEquals(Mode.FAST, Converts.to("fast", Mode.class));
        assertEquals(Mode.SLOW, Converts.to("Slow", Mode.class));
    }

    @Test
    public void enumFailuresNameTheType() {
        for (String bad : new String[] {"NOPE", "f", ""}) {
            try {
                Converts.to(bad, Mode.class);
                fail("应当失败：" + bad);
            } catch (IllegalArgumentException expected) {
                assertTrue(String.valueOf(expected.getMessage()).contains(Mode.class.getName()));
            }
        }
    }

    @Test
    public void arraysSplitOnComma() {
        assertArrayEquals(new int[] {1, 2, 3}, (int[]) Converts.to("1, 2,3", int[].class));
        assertArrayEquals(new String[] {"a", "b"}, (String[]) Converts.to("a,b", String[].class));
        assertArrayEquals(new int[0], (int[]) Converts.to("", int[].class));
    }

    @Test
    public void jdkValueTypes() {
        UUID id = UUID.randomUUID();
        assertEquals(id, Converts.to(id.toString(), UUID.class));
        assertEquals(Locale.SIMPLIFIED_CHINESE, Converts.to("zh_CN", Locale.class));
        assertEquals(StandardCharsets.UTF_8, Converts.to("UTF-8", java.nio.charset.Charset.class));
        assertEquals(Path.of("a", "b"), Converts.to("a/b", Path.class));
        assertEquals(Duration.ofSeconds(30), Converts.to("PT30S", Duration.class));
        assertEquals(LocalDate.of(2026, 12, 15), Converts.to("2026-12-15", LocalDate.class));
        assertEquals(ZoneId.of("Asia/Shanghai"), Converts.to("Asia/Shanghai", ZoneId.class));
        assertEquals(String.class, Converts.to("java.lang.String", Class.class));
    }

    @Test
    public void unsupportedTypesFailWithTheTypeName() {
        try {
            Converts.to("x", java.util.Properties.class);
            fail("不支持的类型必须失败");
        } catch (IllegalArgumentException expected) {
            assertTrue(String.valueOf(expected.getMessage()).contains("java.util.Properties"));
        }
    }

    @Test
    public void primitiveRejectsNullButWrapperDoesNot() {
        try {
            Converts.to(null, int.class);
            fail("原始类型不能接受 null");
        } catch (IllegalArgumentException expected) {
            assertTrue(String.valueOf(expected.getMessage()).contains("int"));
        }
        assertNull(Converts.to(null, Integer.class));
    }

    @Test
    public void badNumberFails() {
        try {
            Converts.to("abc", int.class);
            fail("非法数字必须失败");
        } catch (IllegalArgumentException expected) {
            assertTrue(String.valueOf(expected.getMessage()).length() > 0);
        }
    }

    @Test
    public void sqlTypes() {
        assertEquals(java.sql.Date.valueOf("2026-12-15"),
                Converts.to("2026-12-15", java.sql.Date.class));
        assertEquals(java.sql.Time.valueOf("09:30:00"),
                Converts.to("09:30:00", java.sql.Time.class));
        assertEquals(new java.sql.Timestamp(1700000000000L),
                Converts.to("1700000000000", java.sql.Timestamp.class));
    }

    private enum Mode { FAST, SLOW }
}
