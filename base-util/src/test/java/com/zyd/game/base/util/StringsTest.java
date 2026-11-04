package com.zyd.game.base.util;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * {@link Strings} 的验收：重点是「空白算不算空」这条口径在三个方法上互不矛盾。
 */
public class StringsTest {

    @Test
    public void isEmptyShouldTreatNullAndEmptyAsEmpty() {
        assertTrue(Strings.isEmpty(null));
        assertTrue(Strings.isEmpty(""));
    }

    /**
     * 空白串<b>不算</b>空。这条用例存在的意义是防止有人把 {@code isEmpty} 改成
     * {@code isBlank} 的语义 —— 那会让配置里配成空格的项静默退回默认值。
     */
    @Test
    public void isEmptyShouldNotTreatBlankAsEmpty() {
        assertFalse(Strings.isEmpty(" "));
        assertFalse(Strings.isEmpty("\t\n"));
        assertFalse(Strings.isEmpty("a"));
    }

    @Test
    public void isBlankShouldTreatNullEmptyAndWhitespaceAsBlank() {
        assertTrue(Strings.isBlank(null));
        assertTrue(Strings.isBlank(""));
        assertTrue(Strings.isBlank(" "));
        assertTrue(Strings.isBlank(" \t\r\n"));
        assertFalse(Strings.isBlank(" a "));
    }

    @Test
    public void trimToNullShouldCollapseBlankToNull() {
        assertNull(Strings.trimToNull(null));
        assertNull(Strings.trimToNull(""));
        assertNull(Strings.trimToNull("   "));
        assertNull(Strings.trimToNull("\t\n "));
        assertEquals("abc", Strings.trimToNull("  abc  "));
        assertEquals("a b", Strings.trimToNull(" a b "));
    }

    /**
     * {@link CharSequence} 而不是 {@code String}：{@code StringBuilder} 也要能判空，
     * 否则解析循环里为了判空就得先 {@code toString()} 一次（多一次拷贝，还改变语义）。
     */
    @Test
    public void shouldAcceptAnyCharSequence() {
        StringBuilder builder = new StringBuilder();
        assertTrue(Strings.isEmpty(builder));
        builder.append('x');
        assertFalse(Strings.isEmpty(builder));
    }
}
