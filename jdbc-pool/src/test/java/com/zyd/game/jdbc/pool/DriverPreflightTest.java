package com.zyd.game.jdbc.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.junit.Test;

/**
 * {@link DriverPreflight} 的判定守卫：<b>只报「非空且加载不到」的驱动</b>。
 *
 * <h2>为什么值得测</h2>
 * 这条体检的用途是「把修法写在报错现场」。两类误判都会让它失去价值：
 * <ul>
 *   <li>把<b>空驱动</b>也报成问题 → 每次启动都有一条假 WARN，运维很快就不看了
 *       （而空驱动在 {@link HikariPools} 下是<b>合法</b>的：走 JDBC 4 自动发现）；</li>
 *   <li>把<b>能加载</b>的驱动也报成问题 → 同上，且会让人以为「明明配对了却报错」。</li>
 * </ul>
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link DriverPreflight#findUnloadable} 里对空驱动的 {@code continue} 删掉 →
 * {@link #blankOrNullDriverIsNotReported()} 红。
 */
public class DriverPreflightTest {

    private static final String ABSENT = "com.example.absent.jdbc.Driver";
    private static final String PRESENT = "java.lang.String";

    @Test
    public void reportsOnlyUnloadableDrivers() {
        List<DriverRef> refs = Arrays.asList(
                new DriverRef(ABSENT, "jdbc:mysql://h1/db_a"),
                new DriverRef(ABSENT, "jdbc:mysql://h2/db_b"),
                new DriverRef(PRESENT, "jdbc:mysql://h3/db_c"));

        Map<String, List<String>> result = DriverPreflight.findUnloadable(refs);

        assertEquals("只有加载不到的驱动才算问题", 1, result.size());
        assertEquals("同一个驱动类名要聚合成一条，并列出所有受影响的连接",
                Arrays.asList("jdbc:mysql://h1/db_a", "jdbc:mysql://h2/db_b"), result.get(ABSENT));
        assertFalse("能加载的驱动不得出现在结果里", result.containsKey(PRESENT));
    }

    @Test
    public void blankOrNullDriverIsNotReported() {
        List<DriverRef> refs = new ArrayList<DriverRef>();
        refs.add(new DriverRef("", "jdbc:mysql://h1/db_a"));
        refs.add(new DriverRef("   ", "jdbc:mysql://h1/db_a"));
        refs.add(new DriverRef(null, "jdbc:mysql://h1/db_a"));

        assertTrue("空 / 空白 / null 驱动是合法的（走自动发现），不得报成问题",
                DriverPreflight.findUnloadable(refs).isEmpty());
    }

    @Test
    public void nullCollectionIsSafe() {
        assertTrue(DriverPreflight.findUnloadable(null).isEmpty());
    }

    @Test
    public void emptyCollectionIsSafe() {
        assertTrue(DriverPreflight.findUnloadable(Collections.<DriverRef>emptyList()).isEmpty());
    }

    @Test
    public void reportOnCleanInputLogsNothingButDoesNotThrow() {
        DriverPreflight.report(Collections.singletonList(new DriverRef(PRESENT, "jdbc:mysql://h/db")), null);
        DriverPreflight.report(null, "② 换成不依赖驱动列的连接池实现");
    }

    @Test
    public void isLoadableHandlesBlankInput() {
        assertTrue(DriverPreflight.isLoadable(PRESENT));
        assertFalse(DriverPreflight.isLoadable(ABSENT));
        assertFalse("空白驱动按「不可用」处理，但 findUnloadable 会先把它排除掉，不会报成问题",
                DriverPreflight.isLoadable("  "));
        assertFalse(DriverPreflight.isLoadable(null));
    }
}
