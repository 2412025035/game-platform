package com.zyd.game.gameserver.log;

import java.io.InputStream;
import java.net.URL;
import java.util.List;

import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.AppenderRef;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.ConfigurationFactory;
import org.apache.logging.log4j.core.config.ConfigurationSource;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 守「来源通道 / 严重度通道」这套日志分流不被改坏。
 *
 * <p><b>为什么需要这组断言</b>：日志通道是<b>两侧约定</b>—— 代码里 {@link MainLogger} 定义的
 * 日志器名，与 {@code log4j2-prod.xml} 里按名匹配的 appender。任何一侧单独改名都不会编译失败、
 * 也不会运行报错，只会静默地让日志落进兜底文件。这是最难在事后发现的一类漂移，
 * 所以在这里用一次构建来挡。
 *
 * <p>本用例<b>只解析配置、不启动 appender</b>：断言的是结构（有哪些 appender、谁引用谁、
 * 是否回流根），不产生任何日志文件。
 */
public class LogConfigChannelsTest {

    /** 生产配置必须随包提供（部署靠 -Dlog4j.configurationFile 指过来）。 */
    private static final String PROD_CONFIG = "/log4j2-prod.xml";

    private static Configuration loadProd() throws Exception {
        URL url = LogConfigChannelsTest.class.getResource(PROD_CONFIG);
        assertNotNull("生产日志配置缺失：" + PROD_CONFIG, url);
        LoggerContext context = new LoggerContext("log-config-channels-test");
        try (InputStream in = url.openStream()) {
            ConfigurationSource source = new ConfigurationSource(in, url);
            return ConfigurationFactory.getInstance().getConfiguration(context, source);
        }
    }

    /**
     * 五个落地文件都要在：全量兜底 + 三个来源通道 + 两个严重度通道。
     */
    @Test
    public void prodConfigDeclaresAllChannels() throws Exception {
        Configuration config = loadProd();
        for (String name : List.of("App", "User", "Behavior", "Monitor", "Error", "Warn")) {
            assertNotNull("缺少 appender：" + name, config.getAppender(name));
        }
    }

    /**
     * 来源通道的日志器名必须与 {@link MainLogger} 里的常量一致，且<b>不回流根</b>。
     *
     * <p>回流（{@code additivity=true}）会让指标与用户日志在 {@code app.log} 里再出现一遍，
     * 把兜底文件也淹掉 —— 那正是这次分流要解决的问题。
     */
    @Test
    public void sourceChannelsMatchMainLoggerAndDoNotPropagate() throws Exception {
        Configuration config = loadProd();
        assertSourceChannel(config, MainLogger.userLog.getName(), "User");
        assertSourceChannel(config, MainLogger.behaviorLog.getName(), "Behavior");
        assertSourceChannel(config, MainLogger.monitorLog.getName(), "Monitor");
    }

    private static void assertSourceChannel(Configuration config, String loggerName, String appenderName) {
        LoggerConfig loggerConfig = config.getLoggerConfig(loggerName);
        assertEquals("配置里没有与代码同名的日志器：" + loggerName, loggerName, loggerConfig.getName());
        assertFalse(loggerName + " 必须 additivity=false，否则会重复写进 app.log", loggerConfig.isAdditive());
        assertTrue(loggerName + " 必须引用自己的 appender：" + appenderName,
                loggerConfig.getAppenderRefs().stream().map(AppenderRef::getRef).anyMatch(appenderName::equals));
    }

    /**
     * 严重度通道要从<b>所有</b>来源汇聚：根必须引用 Error 与 Warn，
     * 每个来源通道也要各自引用它们（因为来源通道 additivity=false，不会回流到根）。
     */
    @Test
    public void severityChannelsCollectFromAllSources() throws Exception {
        Configuration config = loadProd();
        List<String> rootRefs = refs(config.getRootLogger());
        assertTrue("根必须写全量 app.log", rootRefs.contains("App"));
        assertTrue("根必须汇聚 ERROR", rootRefs.contains("Error"));
        assertTrue("根必须汇聚 WARN", rootRefs.contains("Warn"));

        for (String loggerName : List.of(MainLogger.userLog.getName(), MainLogger.behaviorLog.getName())) {
            List<String> refs = refs(config.getLoggerConfig(loggerName));
            assertTrue(loggerName + " 的 ERROR 必须进 error.log", refs.contains("Error"));
            assertTrue(loggerName + " 的 WARN 必须进 warn.log", refs.contains("Warn"));
        }
        assertTrue("监控通道的异常必须进 warn.log",
                refs(config.getLoggerConfig(MainLogger.monitorLog.getName())).contains("Warn"));
    }

    private static List<String> refs(LoggerConfig loggerConfig) {
        return loggerConfig.getAppenderRefs().stream().map(AppenderRef::getRef).toList();
    }
}