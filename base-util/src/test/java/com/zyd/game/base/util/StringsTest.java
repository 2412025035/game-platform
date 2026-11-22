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

    /** {@code split} 按<b>字符集合</b>切：相邻分隔符折叠、不 trim（commons-lang3 语义）。 */
    @Test
    public void splitShouldFollowCommonsLangSemantics() {
        assertNull(Strings.split(null, ","));
        assertEquals(0, Strings.split("", ",").length);
        String[] parts = Strings.split(" a ,, b ", ",");
        assertEquals("相邻分隔符折叠，得到 2 段", 2, parts.length);
        assertEquals(" a ", parts[0]);
        assertEquals(" b ", parts[1]);
        // 分隔符集合为空：整串作为一个元素
        String[] single = Strings.split("x", "");
        assertEquals(1, single.length);
        assertEquals("x", single[0]);
        // 字符集合："-" 只按减号切，"a-1" 两段
        assertEquals(2, Strings.split("a-1", "-").length);
    }

    /** {@code split2List} 按<b>正则</b>切且保留空项（与 {@code String#split} 一致）。 */
    @Test
    public void split2ListShouldKeepEmptyItems() {
        assertEquals(3, Strings.split2List("a||b", "\\|").size());
        assertEquals("", Strings.split2List("a||b", "\\|").get(1));
    }

    /** 非法项跳过，不整体失败（配置里常有多余分隔符）。 */
    @Test
    public void splitToLongsShouldSkipInvalidItems() {
        assertEquals(java.util.Arrays.asList(1L, 3L), Strings.splitToLongs("1,x,3", ","));
        assertTrue(Strings.splitToLongs(null, ",").isEmpty());
        assertTrue(Strings.splitToLongs("", ",").isEmpty());
    }

    @Test
    public void joinShouldUseToStringAndSeparator() {
        assertEquals("1,2,3", Strings.join(java.util.Arrays.asList(1, 2, 3), ","));
        assertEquals("1-2", Strings.join(new int[]{1, 2}, "-"));
        assertEquals("a", Strings.join(java.util.Collections.singletonList("a"), ','));
        assertNull(Strings.join((Iterable<?>) null, ","));
    }
}
