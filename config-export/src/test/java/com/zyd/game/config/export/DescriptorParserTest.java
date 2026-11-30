package com.zyd.game.config.export;

import com.zyd.game.config.schema.DescriptorParser;
import com.zyd.game.config.schema.FieldSpec;
import com.zyd.game.config.schema.SheetDescriptor;
import com.zyd.game.config.schema.TableDescriptor;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@link DescriptorParser} 的用例：描述符 XML 的解析与「写错时能不能指名」。
 *
 * <p>重点在错误路径：属性拼错、少写 {@code table} / {@code dataStartRow}、元素名写错、
 * 类型写错 —— 这些如果被静默忽略，后果是「配了没生效」，而产物看起来完全正常。
 */
public class DescriptorParserTest {

    private static TableDescriptor parse(String xml) throws IOException {
        return DescriptorParser.parse(
                new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)), "test.table.xml");
    }

    @Test
    public void 解析多Sheet与全部属性() throws IOException {
        TableDescriptor table = parse("""
                <?xml version="1.0" encoding="UTF-8"?>
                <Table name="item.prop" workbook="item.prop.xlsx">
                  <Sheet name="道具" table="prop" labelRow="1" dataStartRow="3">
                    <Field name="id"       column="编号"     type="int"     key="true"/>
                    <Field name="name"     column="名字"     type="string:..20"/>
                    <Field name="limit"    column="物品上限" type="int:>=0" default="0"/>
                    <Field name="overflow" column="溢出策略" type="enum(clamp,mail,reject,convert)" optional="true"/>
                  </Sheet>
                  <Sheet name="基础货币" table="currency" dataStartRow="3">
                    <Field name="id" column="编号" type="int" key="true"/>
                  </Sheet>
                </Table>
                """);

        assertEquals("item.prop", table.table());
        assertEquals("item.prop.xlsx", table.workbook());
        assertEquals(2, table.sheets().size());

        SheetDescriptor prop = table.forSheet("道具");
        assertNotNull(prop);
        assertEquals("prop", prop.table());
        assertEquals(1, prop.labelRow());
        assertEquals(3, prop.dataStartRow());
        assertEquals(4, prop.fields().size());

        FieldSpec id = prop.fields().get(0);
        assertEquals("id", id.name());
        assertEquals("编号", id.column());
        assertTrue(id.key());
        assertTrue(id.required());

        FieldSpec limit = prop.fields().get(2);
        assertEquals("0", limit.defaultValue());
        assertFalse("有默认值 = 可以空", limit.required());

        FieldSpec overflow = prop.fields().get(3);
        assertFalse("optional=true 表示可以空", overflow.required());
        assertEquals(FieldSpec.FieldKind.ENUM, overflow.kind());

        assertEquals("currency", table.forSheet("基础货币").table());
    }

    @Test
    public void 精确Sheet名不会误命中同前缀的Sheet() throws IOException {
        TableDescriptor table = parse("""
                <Table name="item.prop">
                  <Sheet name="道具" table="prop" dataStartRow="3">
                    <Field name="id" column="编号" type="int" key="true"/>
                  </Sheet>
                </Table>
                """);

        assertNotNull(table.forSheet("道具"));
        // 整串匹配：写精确名时「道具2」「道具使用说明」都不会被命中。
        // 反过来要注意：写通配「道具.*」会连「道具使用说明」一起命中 —— 精确名最安全。
        assertNull(table.forSheet("道具2"));
        assertNull(table.forSheet("道具使用说明"));
    }

    @Test
    public void 缺少table时明确要求产物名() throws IOException {
        try {
            parse("""
                    <Table name="item.prop">
                      <Sheet name="道具" dataStartRow="3">
                        <Field name="id" column="编号" type="int" key="true"/>
                      </Sheet>
                    </Table>
                    """);
            fail("应当报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("缺少属性「table」"));
        }
    }

    @Test
    public void 缺少dataStartRow时明确要求() throws IOException {
        try {
            parse("""
                    <Table name="item.prop">
                      <Sheet name="道具" table="prop">
                        <Field name="id" column="编号" type="int" key="true"/>
                      </Sheet>
                    </Table>
                    """);
            fail("应当报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("缺少 dataStartRow"));
        }
    }

    @Test
    public void 属性拼错时列出允许的属性() throws IOException {
        try {
            parse("""
                    <Table name="item.prop">
                      <Sheet name="道具" table="prop" dataStartline="3">
                        <Field name="id" column="编号" type="int" key="true"/>
                      </Sheet>
                    </Table>
                    """);
            fail("应当报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("dataStartline"));
            assertTrue(e.getMessage(), e.getMessage().contains("允许的属性"));
        }
    }

    @Test
    public void 未知元素报错() throws IOException {
        try {
            parse("""
                    <Table name="item.prop">
                      <Sheets name="道具" table="prop" dataStartRow="3"/>
                    </Table>
                    """);
            fail("应当报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("未知元素"));
        }
    }

    @Test
    public void 根元素必须是Table() throws IOException {
        try {
            parse("<Config><Table name=\"item.prop\"/></Config>");
            fail("应当报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("根元素必须是 <Table>"));
        }
    }

    @Test
    public void 类型写错时指名字段与列() throws IOException {
        try {
            parse("""
                    <Table name="item.prop">
                      <Sheet name="道具" table="prop" dataStartRow="3">
                        <Field name="limit" column="物品上限" type="integer"/>
                      </Sheet>
                    </Table>
                    """);
            fail("应当报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("字段「limit」"));
            assertTrue(e.getMessage(), e.getMessage().contains("物品上限"));
            assertTrue(e.getMessage(), e.getMessage().contains("不认识的类型"));
        }
    }

    @Test
    public void 字段名与列名都不允许重复() throws IOException {
        try {
            parse("""
                    <Table name="item.prop">
                      <Sheet name="道具" table="prop" dataStartRow="3">
                        <Field name="id" column="编号" type="int" key="true"/>
                        <Field name="id" column="名字" type="string"/>
                      </Sheet>
                    </Table>
                    """);
            fail("应当报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("字段名「id」重复"));
        }

        try {
            parse("""
                    <Table name="item.prop">
                      <Sheet name="道具" table="prop" dataStartRow="3">
                        <Field name="id" column="编号" type="int" key="true"/>
                        <Field name="name" column="编号" type="string"/>
                      </Sheet>
                    </Table>
                    """);
            fail("应当报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("列「编号」被两个字段同时引用"));
        }
    }

    @Test
    public void 布尔属性只认true和false() throws IOException {
        try {
            parse("""
                    <Table name="item.prop">
                      <Sheet name="道具" table="prop" dataStartRow="3">
                        <Field name="id" column="编号" type="int" key="1"/>
                      </Sheet>
                    </Table>
                    """);
            fail("应当报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("只能是 true / false"));
        }
    }

    @Test
    public void XML语法错误带行号() {
        try {
            parse("""
                    <Table name="item.prop">
                      <Sheet name="道具" table="prop" dataStartRow="3">
                        <Field name="id" column="编号" type="int" key="true">
                      </Sheet>
                    </Table>
                    """);
            fail("应当报错");
        } catch (IOException | IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("行"));
        }
    }

    @Test
    public void 没有Sheet时报错() throws IOException {
        try {
            parse("<Table name=\"item.prop\"></Table>");
            fail("应当报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("没有任何 <Sheet>"));
        }
    }
}
