package com.zyd.game.gameserver.log;

import org.junit.Test;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * 守「来源通道 / 严重度通道」的分流，以及<b>行格式</b>（logfmt + 完整时间戳）。
 *
 * <p><b>为什么需要这组断言</b>：日志配置是<b>两侧约定</b>—— 代码里 {@link MainLogger} 定义的
 * 日志器名，与 {@code log4j2-prod.xml} 里按名匹配的 appender。任何一侧单独改名都不会编译失败、
 * 也不会运行报错，只会静默地让日志落进兜底文件（或者干脆不落）。这是最难在事后发现的一类漂移。
 *
 * <p><b>为什么直接读 XML 而不启动 log4j</b>：这里断言的是「文件里写了什么」，
 * 不是「运行期解析成什么」。用 DOM 读，既不需要初始化日志上下文、不产生日志文件，
 * 也不会被 classpath 上其它配置干扰。格式约束（{@code ts=} / {@code level=} / 不许补白空格）
 * 恰恰属于「写了什么」这一类，所以在这里守最合适。
 */
public class LogConfigChannelsTest {

    /**
     * 生产配置必须随包提供（部署靠 -Dlog4j.configurationFile 指过来）。
     */
    private static final String PROD_CONFIG = "/log4j2-prod.xml";
    /**
     * 本机开发配置：不落文件，但时间戳同样必须是完整形态。
     */
    private static final String DEV_CONFIG = "/log4j2.xml";

    /**
     * 时间戳的固定前缀：ISO-8601 + 毫秒 + 时区偏移，大盘靠它对齐时间轴。
     */
    private static final String TS = "%d{yyyy-MM-dd'T'HH:mm:ss.SSSXXX}";

    private static void assertSourceChannel(Map<String, LoggerNode> loggers, String loggerName,
                                            String appenderName, boolean aggregatesErrors) {
        LoggerNode node = loggers.get(loggerName);
        assertNotNull("配置里没有与代码同名的日志器：" + loggerName, node);
        assertFalse(loggerName + " 必须 additivity=false，否则会重复写进 app.log", node.additive);
        assertTrue(loggerName + " 必须引用自己的 appender：" + appenderName, node.refs.contains(appenderName));
        assertTrue(loggerName + " 必须汇聚 WARN（warn.log 是全局告警入口）", node.refs.contains("Warn"));
        if (aggregatesErrors) {
            assertTrue(loggerName + " 必须汇聚 ERROR（error.log 是全局错误入口）", node.refs.contains("Error"));
        }
    }

    private static Element load(String resource) throws Exception {
        URL url = LogConfigChannelsTest.class.getResource(resource);
        assertNotNull("日志配置缺失：" + resource, url);
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        // 日志配置是本地受信文件，但仍关掉外部实体：解析器不该因为一个配置就去联网。
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setExpandEntityReferences(false);
        try (InputStream in = url.openStream()) {
            return factory.newDocumentBuilder().parse(in).getDocumentElement();
        }
    }

    /**
     * appender 名 → 展开后的 pattern（appender 普遍写 {@code ${LOG_PATTERN}}，要先按 Properties 展开）。
     */
    private static Map<String, String> resolvePatterns(Element root) {
        Map<String, String> props = properties(root);
        Map<String, String> patterns = new LinkedHashMap<>();
        for (Element appender : children(element(root, "Appenders"))) {
            String name = appender.getAttribute("name");
            Element layout = element(appender, "PatternLayout");
            if (layout == null) {
                continue;
            }
            patterns.put(name, expand(layout.getAttribute("pattern"), props));
        }
        return patterns;
    }

    private static Map<String, String> properties(Element root) {
        Map<String, String> props = new HashMap<>();
        Element properties = element(root, "Properties");
        if (properties != null) {
            for (Element property : children(properties)) {
                // log4j2 的 <Property> 把值写成<b>元素文本</b>，不是 value 属性。
                props.put(property.getAttribute("name"), property.getTextContent().trim());
            }
        }
        return props;
    }

    private static String expand(String text, Map<String, String> props) {
        String result = text;
        for (Map.Entry<String, String> entry : props.entrySet()) {
            result = result.replace("${" + entry.getKey() + "}", entry.getValue());
        }
        return result;
    }

    /**
     * 日志器名 → (additivity, 引用的 appender 列表)；{@code <Root>} 的 key 是空串。
     */
    private static Map<String, LoggerNode> loggers(Element root) {
        Map<String, LoggerNode> loggers = new LinkedHashMap<>();
        Element loggersElement = element(root, "Loggers");
        assertNotNull("缺少 <Loggers>", loggersElement);
        for (Element logger : children(loggersElement)) {
            if ("Logger".equals(logger.getTagName())) {
                String name = logger.getAttribute("name");
                boolean additive = !"false".equals(logger.getAttribute("additivity"));
                loggers.put(name, new LoggerNode(additive, refs(logger)));
            } else if ("Root".equals(logger.getTagName())) {
                loggers.put("", new LoggerNode(true, refs(logger)));
            }
        }
        return loggers;
    }

    // ---------------------------------------------------------------- 解析工具

    private static List<String> refs(Element logger) {
        List<String> refs = new ArrayList<>();
        for (Element ref : children(logger)) {
            if ("AppenderRef".equals(ref.getTagName())) {
                refs.add(ref.getAttribute("ref"));
            }
        }
        return refs;
    }

    private static Element appender(Element root, String name) {
        Element appenders = element(root, "Appenders");
        assertNotNull("缺少 <Appenders>", appenders);
        for (Element appender : children(appenders)) {
            if (name.equals(appender.getAttribute("name"))) {
                return appender;
            }
        }
        return null;
    }

    /**
     * appender 下的一级过滤元素：log4j2 把过滤写成 appender 的子元素（名字以 Filter 结尾）。
     */
    private static List<Element> filters(Element appender) {
        List<Element> result = new ArrayList<>();
        for (Element child : children(appender)) {
            if (child.getTagName().endsWith("Filter")) {
                result.add(child);
            }
        }
        return result;
    }

    private static Element element(Element parent, String tagName) {
        for (Element child : children(parent)) {
            if (tagName.equals(child.getTagName())) {
                return child;
            }
        }
        return null;
    }

    private static List<Element> children(Element parent) {
        List<Element> result = new ArrayList<>();
        if (parent == null) {
            return result;
        }
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            if (node.getNodeType() == Node.ELEMENT_NODE) {
                result.add((Element) node);
            }
        }
        return result;
    }

    @Test
    public void prodConfigDeclaresAllChannels() throws Exception {
        Element root = load(PROD_CONFIG);
        Map<String, String> patterns = resolvePatterns(root);
        for (String name : List.of("App", "User", "Behavior", "Monitor", "Error", "Warn", "Console")) {
            assertNotNull("缺少 appender：" + name, patterns.get(name));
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
        Element root = load(PROD_CONFIG);
        Map<String, LoggerNode> loggers = loggers(root);
        assertSourceChannel(loggers, MainLogger.userLog.getName(), "User", true);
        assertSourceChannel(loggers, MainLogger.behaviorLog.getName(), "Behavior", true);
        assertSourceChannel(loggers, MainLogger.monitorLog.getName(), "Monitor", true);
    }

    /**
     * 严重度通道要从<b>所有</b>来源汇聚：根必须引用 Error 与 Warn，
     * 每个来源通道也要各自引用它们（因为来源通道 additivity=false，不会回流到根）。
     */
    @Test
    public void severityChannelsCollectFromAllSources() throws Exception {
        Element root = load(PROD_CONFIG);
        Map<String, LoggerNode> loggers = loggers(root);
        LoggerNode rootLogger = loggers.get("");
        assertNotNull("缺少 <Root>", rootLogger);
        assertTrue("根必须写全量 app.log", rootLogger.refs.contains("App"));
        assertTrue("根必须汇聚 ERROR", rootLogger.refs.contains("Error"));
        assertTrue("根必须汇聚 WARN", rootLogger.refs.contains("Warn"));
    }

    /**
     * 行格式：每条都是 {@code ts=... level=...} 开头、{@code msg} 结尾，且<b>没有补白空格</b>。
     *
     * <p>这条断言守的是「能被大盘切词」：{@code %-5level} 会输出 {@code INFO }（补一个空格），
     * 按空格切词就多出一个空字段；{@code %d} 不给格式则没有时区，跨机房无法对齐。
     */
    @Test
    public void prodPatternsAreLogfmtWithFullTimestamp() throws Exception {
        Element root = load(PROD_CONFIG);
        Map<String, String> patterns = resolvePatterns(root);
        for (String name : List.of("App", "User", "Behavior", "Monitor", "Error", "Warn", "Console")) {
            String pattern = patterns.get(name);
            assertTrue(name + " 的时间戳必须带日期与时区偏移：" + pattern,
                    pattern.startsWith("ts=" + TS));
            assertTrue(name + " 必须有 level 字段：" + pattern, pattern.contains(" level=%level"));
            assertFalse(name + " 不能用 %-5level：补白空格会把 logfmt 切出空字段：" + pattern,
                    pattern.contains("%-5level"));
            assertTrue(name + " 必须以 msg 结尾并换行：" + pattern, pattern.endsWith("%msg%n"));
        }
        String monitor = patterns.get("Monitor");
        assertFalse("监控通道的消息本身就是 logfmt，不能再套一层 msg=（否则值里出现 '=' 无法切词）：" + monitor,
                monitor.contains("msg="));
    }

    /**
     * 严重度 appender 的过滤：<b>一个 appender 只能挂一个</b>，且各自只收自己那一档。
     *
     * <p>这条守的是一个实测踩到的坑：log4j2 2.26.1 里同一 appender 写第二个过滤元素
     * （比如「先 DENY ERROR、再 ACCEPT WARN」）会报
     * {@code appender RollingFile has no parameter that matches element ThresholdFilter}，
     * 并把<b>两个过滤一起丢掉</b> —— 当时 warn.log 里同时出现了 INFO 与 ERROR。
     * 单条 {@code LevelRangeFilter} 表达上下界即可，不需要串联。
     */
    @Test
    public void severityAppendersUseSingleExactFilter() throws Exception {
        Element root = load(PROD_CONFIG);
        Element error = appender(root, "Error");
        Element warn = appender(root, "Warn");
        assertNotNull("缺少 Error appender", error);
        assertNotNull("缺少 Warn appender", warn);
        assertEquals("Error 只能挂一个过滤元素（多个会被 log4j2 一起丢掉）：" + filters(error),
                1, filters(error).size());
        assertEquals("Warn 只能挂一个过滤元素（多个会被 log4j2 一起丢掉）：" + filters(warn),
                1, filters(warn).size());

        Element errorFilter = filters(error).get(0);
        assertEquals("Error 用 ThresholdFilter 收 ERROR 及以上", "ThresholdFilter", errorFilter.getTagName());
        assertEquals("ERROR", errorFilter.getAttribute("level"));
        assertEquals("ACCEPT", errorFilter.getAttribute("onMatch"));

        Element warnFilter = filters(warn).get(0);
        assertEquals("Warn 用 LevelRangeFilter 精确收 WARN", "LevelRangeFilter", warnFilter.getTagName());
        assertEquals("WARN", warnFilter.getAttribute("minLevel"));
        assertEquals("WARN", warnFilter.getAttribute("maxLevel"));
        assertEquals("ACCEPT", warnFilter.getAttribute("onMatch"));
        assertEquals("DENY", warnFilter.getAttribute("onMismatch"));
    }

    /**
     * 本机开发配置也要带完整时间戳。
     *
     * <p>只打 {@code HH:mm:ss.SSS} 是这里曾经的真实问题：跨天的日志排不了序，
     * 出问题的时刻也没法和线上对齐。
     */
    @Test
    public void devPatternHasDateAndOffset() throws Exception {
        Element root = load(DEV_CONFIG);
        String pattern = resolvePatterns(root).get("Console");
        assertNotNull("开发配置缺少 Console appender", pattern);
        assertTrue("开发配置的时间戳必须带日期与时区偏移：" + pattern, pattern.contains(TS));
    }

    private static final class LoggerNode {
        final boolean additive;
        final List<String> refs;

        LoggerNode(boolean additive, List<String> refs) {
            this.additive = additive;
            this.refs = refs;
        }
    }
}