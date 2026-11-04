package com.zyd.game.windowbench;

import org.junit.Test;

import java.util.Arrays;
import java.util.Map;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 命令行拆分的回归。
 * <p>
 * 这一组用例的由来是一个真实事故：{@code SingleRunMain.run} 原来写成
 * "先把命令默认成 sweep，再无脑剥掉第一个参数"，于是<b>无参数</b>（= IDE 里点 Run）
 * 会执行 {@code Arrays.copyOfRange(args, 1, 0)} 抛 {@code IllegalArgumentException("1 > 0")}，
 * 用户只看到"失败: 1 > 0"，完全无从下手 —— 也就是说这条最常见的入口从来没跑通过。
 * 现在拆成纯函数，三种情形都正着测。
 */
public class OptionsTest {

    @Test
    public void noArgumentsShouldFallBackToDefaultSubCommand() {
        Options.SubCommand parsed = Options.split(new String[0]);
        assertEquals("无参数必须走默认子命令，而不是抛异常",
                Options.DEFAULT_SUBCOMMAND, parsed.name());
        assertEquals(0, parsed.args().length);
        assertFalse("没显式给子命令时，上层要能识别出来（用于提示「按默认跑了什么」）", parsed.explicit());
    }

    @Test
    public void nullArgumentsShouldBehaveLikeEmpty() {
        Options.SubCommand parsed = Options.split(null);
        assertEquals(Options.DEFAULT_SUBCOMMAND, parsed.name());
        assertEquals(0, parsed.args().length);
    }

    @Test
    public void optionsFirstShouldKeepThemAndUseDefaultSubCommand() {
        Options.SubCommand parsed = Options.split(new String[]{"--io=10", "--windows=64"});
        assertEquals(Options.DEFAULT_SUBCOMMAND, parsed.name());
        assertArrayEquals(new String[]{"--io=10", "--windows=64"}, parsed.args());
        assertFalse(parsed.explicit());
    }

    @Test
    public void explicitSubCommandShouldBeStrippedFromOptions() {
        Options.SubCommand parsed = Options.split(new String[]{"single", "--window=128", "--io=10"});
        assertEquals("single", parsed.name());
        assertArrayEquals(new String[]{"--window=128", "--io=10"}, parsed.args());
        assertTrue(parsed.explicit());
    }

    @Test
    public void subCommandWithoutOptionsShouldWork() {
        Options.SubCommand parsed = Options.split(new String[]{"calibrate"});
        assertEquals("calibrate", parsed.name());
        assertEquals(0, parsed.args().length);
    }

    @Test
    public void parseShouldIgnoreNonOptionTokensAndTreatBareKeyAsTrue() {
        Map<String, String> options = Options.parse(new String[]{"--io=10", "sweep", "--dry", "--out=E:\\r"});
        assertEquals("10", options.get("io"));
        assertEquals("没有等号的键记为 true", "true", options.get("dry"));
        assertEquals("E:\\r", options.get("out"));
        assertFalse("非 -- 开头的词（子命令）要被忽略", options.containsKey("sweep"));
    }

    @Test
    public void intListShouldUseDefaultWhenMissingOrBlank() {
        assertArrayEquals(BenchPlan.DEFAULT_WINDOWS,
                Options.intList(Map.of(), "windows", BenchPlan.DEFAULT_WINDOWS));
        assertArrayEquals(BenchPlan.DEFAULT_WINDOWS,
                Options.intList(Map.of("windows", "  "), "windows", BenchPlan.DEFAULT_WINDOWS));
        assertArrayEquals(new int[]{16, 32}, Options.intList(Map.of("windows", "16,32"), "windows",
                BenchPlan.DEFAULT_WINDOWS));
        assertTrue(Arrays.equals(new int[]{7}, Options.intList(Map.of("windows", "7"), "windows",
                BenchPlan.DEFAULT_WINDOWS)));
    }
}
