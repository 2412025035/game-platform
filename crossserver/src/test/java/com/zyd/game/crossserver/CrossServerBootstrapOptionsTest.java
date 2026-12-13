package com.zyd.game.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.file.Path;

import org.junit.Test;

/**
 * {@code CrossServerBootstrap.Options} 的参数解析。
 *
 * <p><b>为什么守「不给 --config 也能起」</b>：发行包的启动脚本和 {@code scripts/dev-run.ps1}
 * 都把「配置文件放哪」交给默认值，而不是在命令行里拼一长串参数。默认值一旦被改回「必需」，
 * 表现是脚本里少一个参数就报用法错误 —— 那是启动路径上最容易悄悄退化的一处。
 */
public class CrossServerBootstrapOptionsTest {

    @Test
    public void configShouldDefaultToDeployRelativePropertiesFile() {
        CrossServerBootstrap.Options options = CrossServerBootstrap.Options.parse(new String[0]);
        assertEquals(Path.of("config", "crossserver.properties"), options.config());
        assertEquals(0L, options.seconds());
        assertTrue(!options.help());
    }

    @Test
    public void explicitConfigShouldWinOverDefault() {
        CrossServerBootstrap.Options options =
                CrossServerBootstrap.Options.parse(new String[] {"--config=custom.properties", "--seconds=30"});
        assertEquals(Path.of("custom.properties"), options.config());
        assertEquals(30L, options.seconds());
    }

    @Test
    public void blankConfigValueShouldStillBeRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> CrossServerBootstrap.Options.parse(new String[] {"--config="}));
    }

    @Test
    public void unknownArgumentShouldStillBeRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> CrossServerBootstrap.Options.parse(new String[] {"--cfg=typo.properties"}));
    }
}
