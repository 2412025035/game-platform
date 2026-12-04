package com.zyd.game.config.schema;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@link TypeText} 的用例：文法解析、报错文案、以及「解析→生成→解析」等价。
 *
 * <p>为什么重点测往返：schema 文件与 Excel 表头用的是同一份文法，
 * 往返不等价意味着「从 Excel 读进来、写成 schema 文件、服务器再读」会得到不同的规则 ——
 * 而这类不一致只在某个字段上偶发，靠人看是发现不了的。
 */
public class TypeTextTest {

    private static FieldSpec parse(String text) {
        return TypeText.parse(text, "f", "字段", false);
    }

    @Test
    public void 解析整数与各种边界() {
        FieldSpec plain = parse("int");
        assertEquals(FieldSpec.FieldKind.INT, plain.kind());
        assertNull(plain.min());
        assertNull(plain.max());
        assertTrue(plain.required());

        FieldSpec exclusive = parse("int:>0");
        assertEquals(Long.valueOf(1), exclusive.min());

        FieldSpec inclusive = parse("int:>=0");
        assertEquals(Long.valueOf(0), inclusive.min());

        FieldSpec upper = parse("int:..9999");
        assertEquals(Long.valueOf(9999), upper.max());

        FieldSpec range = parse("int:1..9999");
        assertEquals(Long.valueOf(1), range.min());
        assertEquals(Long.valueOf(9999), range.max());
    }

    @Test
    public void 末尾问号表示可空() {
        assertFalse(parse("int?").required());
        assertFalse(parse("string:..20?").required());
        assertFalse(parse("ref(hero)?").required());
    }

    @Test
    public void 解析枚举并保序() {
        FieldSpec spec = parse("enum(clamp,mail,reject,convert)");
        assertEquals(FieldSpec.FieldKind.ENUM, spec.kind());
        assertEquals(List.of("clamp", "mail", "reject", "convert"), List.copyOf(spec.enumValues()));
    }

    @Test
    public void 解析外键与父表完整性标记() {
        FieldSpec ref = parse("ref(hero)");
        assertEquals(FieldSpec.FieldKind.REF, ref.kind());
        assertEquals("hero", ref.refTarget());
        assertFalse(ref.refRequireAll());

        FieldSpec all = parse("ref(hero)!");
        assertTrue(all.refRequireAll());
    }

    @Test
    public void 解析字符串长度与日期() {
        assertEquals(Integer.valueOf(20), parse("string:..20").maxLength());
        assertEquals(FieldSpec.FieldKind.DATE, parse("date").kind());
        assertEquals(FieldSpec.FieldKind.DECIMAL, parse("decimal").kind());
        assertEquals(FieldSpec.FieldKind.BOOL, parse("bool").kind());
    }

    @Test
    public void 往返等价() {
        String[] texts = {
                "int", "int:>=1", "int:..9999", "int:1..9999",
                "decimal", "bool", "string", "string:..20", "date",
                "enum(a,b,c)", "ref(hero)", "ref(hero)!",
                "int?", "string:..8?", "enum(x,y)?", "ref(hero)!?"
        };
        for (String text : texts) {
            FieldSpec first = parse(text);
            String rendered = TypeText.format(first);
            FieldSpec second = TypeText.parse(rendered, "f", "字段", false);
            assertEquals("往返后字段不一致：" + text + " -> " + rendered, first, second);
        }
    }

    @Test
    public void 大于零写回为大于等于一() {
        // 内部只存闭区间下界：>0 与 >=1 等价，统一写法让两次导出产生同样的文本。
        assertEquals("int:>=1", TypeText.format(parse("int:>0")));
    }

    @Test
    public void 非法输入给出可用文法() {
        String[] bad = {"", "  ", "?", "integer", "int:0", "int:5..1", "int:>9223372036854775807",
                "string:20", "string:..0", "enum()", "enum(a,,b)", "enum(a,a)", "ref()", "ref(a b)",
                "ref(hero)x", "ref(hero"};
        for (String text : bad) {
            try {
                parse(text);
                fail("应当报错：" + text);
            } catch (IllegalArgumentException e) {
                assertTrue("消息里应给出可用文法：" + text + " -> " + e.getMessage(),
                        e.getMessage() != null && !e.getMessage().isEmpty());
            }
        }
    }
}
