package com.zyd.game.actor.pool;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * {@code actor/actor_runtime.xml}（classpath 上那一份）必须是可解析的合法 XML。我加这条是因为它平时没人读。
 * <p>
 * 为什么值得单独一条用例：这份配置**不是**每个执行路径都会读到 ——
 * 压测工程的子进程用的是自己生成的临时配置（置于 classpath 最前），父进程也不加载
 * {@link ActorRuntimeConfig}。所以把这份文件改坏之后，压测能照常跑几十分钟毫无异常，
 * 直到 IDE/Maven 把资源拷进 {@code target/classes}、有东西真的去读它时才集中爆掉。
 * <p>
 * <b>实测事故（2026-09-20）</b>：在 {@code <Module>} 的说明注释里写了命令行选项
 * {@code --targets=...}，而 XML 注释不允许出现连续两个减号
 * （{@code The string "--" is not permitted within comments}）。
 * 结果：{@code 上游基础框架工程} 的 30 条用例全挂（首条报 {@code SAXParseException}，
 * 其余是 {@code NoClassDefFoundError: ActorRuntimeConfig$SharedConfig} 的连锁失败 ——
 * 真正的错因被淹没在连锁里），正在跑的游戏服也随之启动失败。
 * 本用例把那 30 条连锁失败收敛成一条带**行号**的明确报错。
 */
public class ActorRuntimeXmlResourceTest {

    /**
     * classpath 上的配置路径。我用常量写死它，好与 {@code ActorRuntimeConfig} 读的保持同一份。
     */
    private static final String RESOURCE = "actor-pool/actor_runtime.xml";

    /**
     * 注释块里不允许出现连续两个减号。我把它做成用例，是因为这是 XML 语法限制、踩了会整份解析失败。
     * <p>
     * 单独检查（而不是只靠解析）的原因：解析失败时报的是 SAX 的英文消息 + 行列号，
     * 而"注释里有连续两个减号"这个原因值得直接写出来 —— 它最容易发生在
     * "在注释里写命令行示例"的时候。
     */
    @Test
    public void commentsMustNotContainDoubleDash() throws Exception {
        String xml = readResource();
        int index = 0;
        int line = 1;
        while (true) {
            int start = xml.indexOf("<!--", index);
            if (start < 0) {
                break;
            }
            int end = xml.indexOf("-->", start + 4);
            assertTrue("注释未闭合（从第 " + lineOf(xml, start) + " 行开始）", end > 0);
            String body = xml.substring(start + 4, end);
            assertTrue("第 " + lineOf(xml, start) + " 行开始的 XML 注释里出现了连续两个减号：\n"
                            + "  " + firstLineWithDoubleDash(body)
                            + "\nXML 注释不允许 \"--\"（踩过的例子：在注释里写命令行选项 --targets=...）。"
                            + "改成不带减号的写法，或把示例挪到别处。",
                    !body.contains("--"));
            index = end + 3;
        }
    }

    /**
     * classpath 上那一份必须能真正解析出来，且三个 lane 与类型 cap 自洽。
     * <p>
     * 用 {@code parse} 而不是 {@code getInstance()}：后者是单例，一旦初始化失败会被 JVM
     * 记住（后续访问抛 {@code NoClassDefFoundError}），报错信息反而更难读。
     */
    @Test
    public void classpathResourceParsesAndOverridesAreConsistent() throws Exception {
        ActorRuntimeConfig config = ActorRuntimeConfig.parse(
                new ByteArrayInputStream(readResource().getBytes(StandardCharsets.UTF_8)));

        for (ActorLane lane : ActorLane.registered()) {
            ActorRuntimeConfig.LaneConfig laneConfig = config.laneConfig(lane);
            assertTrue("每个 lane 必须声明窗口来源: " + lane,
                    laneConfig.maxConcurrentTasks() > 0 || laneConfig.windowFactorOverride() > 0);
            assertTrue("lane 窗口必须 >= 1: " + lane, config.laneWindow(lane) >= 1);
        }

        Map<String, Integer> caps = config.typePermitOverrides();
        assertNotNull(caps);
        for (Map.Entry<String, Integer> entry : caps.entrySet()) {
            assertTrue("<Type> 的 cap 必须 >= 1: " + entry, entry.getValue() >= 1);
            assertEquals("按类型查 cap 要返回配置值: " + entry,
                    (int) entry.getValue(), config.typeCap(entry.getKey()).getAsInt());
            assertEquals("来源要标成 config(<Type>): " + entry,
                    "config(<Type>)", config.typePermitSource(entry.getKey()));
        }
    }

    /**
     * 读 classpath 上的配置。我按运行期同一个路径读，避免测的是一份、跑的是另一份。
     */
    private static String readResource() throws Exception {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        try (InputStream input = loader.getResourceAsStream(RESOURCE)) {
            assertNotNull("classpath 上找不到 " + RESOURCE
                    + "（资源没被构建拷进 target/classes？）", input);
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /**
     * 字符下标 → 行号。我把报错定位到能直接打开的那一行，而不是只给一个偏移量。
     */
    private static int lineOf(String text, int index) {
        int line = 1;
        for (int i = 0; i < index && i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    private static String firstLineWithDoubleDash(String body) {
        for (String line : body.split("\n")) {
            if (line.contains("--")) {
                return line.trim();
            }
        }
        return body.trim();
    }
}