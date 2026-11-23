package com.zyd.game.base.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.util.Collections;
import java.util.Map;

import org.junit.Test;

/**
 * {@link Templates} 的验收：占位符替换与「缺失原样保留」。
 *
 * <p><b>为什么缺失要原样保留</b>：静默替换成空会让 {@code CREATE TABLE `${TableName}`}
 * 变成建一张名字为空的表 —— 失败点离原因很远。原样保留至少会让 SQL 报语法错。
 */
public class TemplatesTest {

    @Test
    public void replacesKnownPlaceholders() {
        Map<String, String> values = Collections.singletonMap("TableName", "UserMonitorLogs20261119");
        assertEquals("INSERT INTO `UserMonitorLogs20261119`(`a`)VALUES(?)",
                Templates.render("INSERT INTO `${TableName}`(`a`)VALUES(?)", values));
    }

    @Test
    public void keepsUnknownPlaceholders() {
        assertEquals("`${Missing}`", Templates.render("`${Missing}`", Collections.emptyMap()));
    }

    @Test
    public void nullAndPlainTextAreReturnedAsIs() {
        assertNull(Templates.render(null, Collections.emptyMap()));
        assertEquals("no placeholders", Templates.render("no placeholders", Collections.emptyMap()));
    }

    @Test
    public void handlesMultiplePlaceholders() {
        java.util.Map<String, String> values = new java.util.HashMap<String, String>();
        values.put("a", "1");
        values.put("b", "2");
        assertEquals("1-2-1", Templates.render("${a}-${b}-${a}", values));
    }
}
