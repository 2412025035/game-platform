package com.zyd.game.base.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Map;

import org.junit.Test;

/**
 * {@link Logs} 的<b>格式契约</b>：事件名与字段名的校验、值的转义。
 *
 * <p>这些规则存在的唯一目的是「监控大板能稳定解析」。所以用例断言的是**文本形状**，
 * 不是「差不多能看」—— 形状一变，看板的聚合就静默失效，而日志本身看起来一切正常。
 */
public class LogsTest {

    @Test
    public void formatShouldPutEventFirstThenFieldsInOrder() {
        Map<String, Object> fields = Logs.fields("purpose", "ranking", "alerts", 2, "published", true);
        assertEquals("event=warzone.tick purpose=ranking alerts=2 published=true",
                Logs.format("warzone.tick", fields));
    }

    @Test
    public void emptyFieldsShouldStillProduceEventOnly() {
        assertEquals("event=warzone.tick", Logs.format("warzone.tick", Logs.fields()));
        assertEquals("event=warzone.tick", Logs.format("warzone.tick", null));
    }

    @Test
    public void nullValueShouldBeWrittenNotDropped() {
        // 丢字段会让看板以为「这条日志没有这个维度」，比记成 null 更容易误判
        assertEquals("event=x.y reason=null", Logs.format("x.y", Logs.fields("reason", null)));
    }

    @Test
    public void valuesWithSpacesQuotesOrEqualsShouldBeQuotedAndEscaped() {
        Map<String, Object> fields = Logs.fields(
                "summary", "3 项待发",
                "quoted", "a\"b",
                "path", "C:\\temp",
                "expr", "a=b");
        String line = Logs.format("warzone.tick", fields);
        assertEquals("event=warzone.tick summary=\"3 项待发\" quoted=\"a\\\"b\" path=\"C:\\\\temp\" expr=\"a=b\"",
                line);
        assertTrue("必须仍然是一条单行日志（不能带换行）", !line.contains("\n"));
    }

    @Test
    public void emptyValueShouldBeAnEmptyQuotedString() {
        assertEquals("event=x.y value=\"\"", Logs.format("x.y", Logs.fields("value", "")));
    }

    @Test
    public void invalidEventNameShouldBeRejected() {
        for (String bad : new String[]{"WarzoneTick", "warzone_tick", "warzone-tick", "warzone..tick", ".warzone"}) {
            try {
                Logs.format(bad, Logs.fields());
                fail("事件名「" + bad + "」必须被拒绝：它是看板的聚合键，随手写会让曲线断成几条");
            } catch (IllegalArgumentException expected) {
                assertTrue("消息要说明格式，实际：" + expected.getMessage(),
                        expected.getMessage().contains("小写 + 点分"));
            }
        }
    }

    @Test
    public void invalidFieldNameShouldBeRejected() {
        for (String bad : new String[]{"a b", "a.b", "1abc", "", "a-b"}) {
            try {
                Logs.format("x.y", Logs.fields(bad, 1));
                fail("字段名「" + bad + "」必须被拒绝：带空格或点会破坏 k=v 的解析");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("字母/数字/下划线"));
            }
        }
    }

    @Test
    public void oddArgumentCountShouldBeRejected() {
        try {
            Logs.fields("a", 1, "b");
            fail("键值必须成对");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("成对"));
        }
    }

    @Test
    public void nonStringKeyShouldBeRejected() {
        try {
            Logs.fields(1, "value");
            fail("字段名必须是字符串");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("字段名必须是字符串"));
        }
    }

    @Test
    public void fieldsShouldBeImmutable() {
        Map<String, Object> fields = Logs.fields("a", 1);
        try {
            fields.put("b", 2);
            fail("字段表必须不可变（避免调用方在 sink 里改到别处的字段）");
        } catch (UnsupportedOperationException expected) {
            // ok
        }
    }
}
