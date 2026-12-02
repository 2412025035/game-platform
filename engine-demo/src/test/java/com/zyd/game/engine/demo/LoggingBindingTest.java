package com.zyd.game.engine.demo;

import com.zyd.game.engine.api.log.EngineLogger;
import org.junit.Test;
import org.slf4j.ILoggerFactory;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * <b>本模块必须自带可用的日志绑定</b>（2026-10-20 我实测踩到的坑）。
 *
 * <h2>我为什么加这条用例</h2>
 * engine 只用 SLF4J 门面（{@code engine-api} 里只有 {@code slf4j-api}），绑定由运行方提供。
 * 而 {@link RunEngine} 是"能单独起一个引擎进程"的入口 —— 没有绑定时：
 * <ol>
 *   <li>{@code EngineLogger.ensureInit()} 抛 {@code Init Engine Logger fail!}；</li>
 *   <li>这条消息本身要经过那个（NOP）日志器，于是<b>被吞掉</b>；</li>
 *   <li>使用者只看到 {@code [RunEngine] 引擎启动失败（见上方日志）}，而上方<b>一行日志都没有</b>。</li>
 * </ol>
 * 现象是"启动失败但没有任何原因"，我第一反应是去查 {@code .\config\port.txt} ——
 * 而根因只是少了一个 jar。所以我把它变成一条会红的用例，而不是写进文档靠人记。
 *
 * <h2>我的两条断言各守一半</h2>
 * <ul>
 *   <li>{@link #engineLoggerHasARealBinding()}：<b>行为</b>层面 —— 当前 classpath 上真的有绑定，
 *       且 ERROR 级别是开的（与 {@code EngineLogger.ensureInit()} 用同一条判据，所以它与
 *       "引擎能否启动"是 1:1 的）；</li>
 *   <li>{@link #log4j2BindingIsNotTestScoped()}：<b>结构</b>层面 —— 光有前一条不够：
 *       把依赖改成 {@code <scope>test</scope>} 时，测试 classpath 仍然有它（用例照绿），
 *       而 {@code RunEngine} 的运行时 classpath 没有（开箱即失败）。所以我必须再读一次 pom。</li>
 * </ul>
 *
 * <h2>敏感性验证</h2>
 * ① 删掉 {@code log4j-slf4j2-impl} 依赖 → 两条都失败；
 * ② 只把它改成 {@code <scope>test</scope>} → <b>只有</b>结构那条失败（这正是我加它的理由）。
 */
public class LoggingBindingTest {

    /** 我要确认存在一个真实绑定，且 ERROR 级别是开的 —— 否则 {@code ensureInit()} 会抛，而消息会被 NOP 吞掉。 */
    @Test
    public void engineLoggerHasARealBinding() {
        ILoggerFactory factory = LoggerFactory.getILoggerFactory();
        assertNotNull("SLF4J 必须能拿到一个 ILoggerFactory（null 说明装配有问题）", factory);
        assertFalse("当前绑定是 NOPLoggerFactory：本模块必须自带 log4j-slf4j2-impl（或其它真实绑定），"
                        + "否则 RunEngine 会以「启动失败、上方无日志」的形式失败。实际绑定："
                        + factory.getClass().getName(),
                factory.getClass().getName().endsWith("NOPLoggerFactory"));
        assertTrue("EngineLogger.defaultLog.isErrorEnabled() 为 false —— EngineLogger.ensureInit() "
                        + "会因此抛 Init Engine Logger fail!，而那条消息本身也被吞掉。"
                        + "请检查 log4j2.xml 的 root/logger 级别与绑定是否都在 classpath 上。",
                EngineLogger.defaultLog.isErrorEnabled());
    }

    /**
     * 日志配置必须随模块提供：没有它 log4j2 会退回"只有 ERROR 打到控制台"的默认配置，
     * 于是启动期的 INFO 行（{@code listening on ...}）看不到 —— 而那是我判断"绑到哪个端口"的唯一依据。
     */
    @Test
    public void log4j2ConfigIsOnTheClasspath() {
        assertNotNull("engine-demo 必须随包提供 log4j2.xml（控制台、INFO 级、Netty 压到 WARN）："
                        + "缺了它 log4j2 会退回只打 ERROR 的默认配置，启动日志里的 "
                        + "listening on ... 就看不到了",
                LoggingBindingTest.class.getResource("/log4j2.xml"));
    }

    /**
     * <b>结构守卫</b>：这两个依赖必须是"运行时可见"的作用域（缺省 {@code compile} 或 {@code runtime}），
     * 不能是 {@code test} / {@code provided}。
     * <p>
     * <b>我为什么非要有它</b>：行为断言（上一条）在 surefire 里跑，而 surefire 的 classpath 含 test 作用域 ——
     * 于是"依赖被降成 test"这种退化在行为断言上<b>完全看不见</b>，只有真正
     * {@code java -cp ... RunEngine} 时才会炸。这类"测试绿、运行时炸"的缺口，我只能靠读 pom 补。
     * <p>
     * 我读的是<b>本模块的 pom</b>（surefire 的工作目录就是模块根），所以不需要额外依赖。
     */
    @Test
    public void log4j2BindingIsNotTestScoped() throws Exception {
        Path pom = Path.of("pom.xml");
        if (!Files.isRegularFile(pom)) {
            fail("找不到本模块的 pom.xml（当前目录 " + Path.of("").toAbsolutePath() + "）："
                    + "本用例靠它检查依赖作用域，工作目录被改过就会失效 —— 请修 surefire 的 workingDirectory，"
                    + "不要删掉这条断言");
        }
        Map<String, String> scopes = dependencyScopes(pom);
        for (String artifact : List.of("log4j-slf4j2-impl", "log4j-core")) {
            String scope = scopes.get(artifact);
            if (scope == null) {
                fail("engine-demo/pom.xml 缺少 " + artifact + " 依赖：没有它 RunEngine 开箱即失败，"
                        + "而失败原因会被 NOP logger 吞掉（只看到「引擎启动失败」，上方无日志）");
            }
            if ("test".equals(scope) || "provided".equals(scope)) {
                fail("engine-demo/pom.xml 里 " + artifact + " 的作用域是 " + scope
                        + "：测试 classpath 仍然有它（行为断言照绿），但 RunEngine 的运行时 classpath 没有 —— "
                        + "这正是「测试绿、运行时炸」的形状。请改成 runtime 或去掉 scope");
            }
        }
    }

    /** 我把 pom 读成 {@code artifactId -> scope}（缺省按 Maven 语义记作 compile），只为了上面那条结构守卫。 */
    private static Map<String, String> dependencyScopes(Path pom) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        // 我关掉外部实体：这个 pom 是本仓库自己的文件，但没有理由为读它开一个 XXE 面。
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        Document document = factory.newDocumentBuilder().parse(pom.toFile());
        Map<String, String> scopes = new LinkedHashMap<>();
        NodeList dependencies = document.getElementsByTagName("dependency");
        for (int i = 0; i < dependencies.getLength(); i++) {
            Element dependency = (Element) dependencies.item(i);
            String artifactId = textOf(dependency, "artifactId");
            if (artifactId == null) {
                continue;
            }
            String scope = textOf(dependency, "scope");
            scopes.put(artifactId, scope == null || scope.isBlank() ? "compile" : scope.trim());
        }
        return scopes;
    }

    private static String textOf(Element parent, String tagName) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child.getNodeType() == Node.ELEMENT_NODE && tagName.equals(child.getNodeName())) {
                return child.getTextContent().trim();
            }
        }
        return null;
    }
}
