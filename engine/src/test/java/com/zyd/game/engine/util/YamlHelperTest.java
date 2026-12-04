package com.zyd.game.engine.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.Test;
import com.zyd.game.engine.config.EngineConfigYaml;

/**
 * {@link YamlHelper} 的合并/绑定语义。
 * <p>
 * 这组用例锁住的是 A3 改造的核心一句话：<b>只有 override 里"出现"的键才覆盖 base</b>。
 * <p>
 * 为什么值得专门写用例：被替换掉的旧实现是"逐字段判断值是否等于代码默认值"
 * （{@code src.getTcpServerPort() != 61234}），它有两个必然错误：
 * <ol>
 *   <li><b>显式配成默认值 = 没配</b>：把端口写回 61234，工作区配置反而会被基础配置覆盖；
 *       这一条由 {@link #overrideValueEqualToCodeDefaultStillWins()} 钉住；</li>
 *   <li><b>未出现的键会丢</b>：旧实现只复制"非默认值"，漏一个字段就静默失效；
 *       这一条由 {@link #keyAbsentInOverrideFallsBackToBase()} 钉住。</li>
 * </ol>
 * 用内存 Map 而不是临时文件：合并与绑定都是纯函数，不需要落盘（只有"文件缺失"那一条需要文件系统）。
 */
public class YamlHelperTest {

    @Test
    public void overrideValueEqualToCodeDefaultStillWins() {
        // base 把端口配成 9999，override 显式写回代码默认值 61234 —— 必须按 61234 生效
        Map<String, Object> base = map("tcpServerPort", 9999);
        Map<String, Object> override = map("tcpServerPort", 61234);

        EngineConfigYaml config = YamlHelper.bind(YamlHelper.deepMerge(base, override), EngineConfigYaml.class);

        assertEquals("override 显式写出的值必须生效，哪怕它恰好等于代码默认值",
                61234, config.getTcpServerPort());
    }

    @Test
    public void keyAbsentInOverrideFallsBackToBase() {
        Map<String, Object> base = map("tcpInByteNumLimit", 4096);
        Map<String, Object> override = map("tcpServerPort", 7000);

        EngineConfigYaml config = YamlHelper.bind(YamlHelper.deepMerge(base, override), EngineConfigYaml.class);

        assertEquals("override 未出现的键必须保留 base 的值", 4096, config.getTcpInByteNumLimit());
        assertEquals(7000, config.getTcpServerPort());
    }

    @Test
    public void nestedMapMergesPerKeyInsteadOfReplacingWholeBlock() {
        Map<String, Object> base = new LinkedHashMap<>();
        Map<String, Object> baseSession = new LinkedHashMap<>();
        baseSession.put("idleStartTimeS", 100);
        baseSession.put("idleKickoutTimeS", 200);
        base.put("session", baseSession);

        Map<String, Object> override = new LinkedHashMap<>();
        Map<String, Object> overrideSession = new LinkedHashMap<>();
        overrideSession.put("idleKickoutTimeS", 300);
        override.put("session", overrideSession);

        EngineConfigYaml config = YamlHelper.bind(YamlHelper.deepMerge(base, override), EngineConfigYaml.class);

        assertEquals("override 只写了 idleKickoutTimeS，同块内的 idleStartTimeS 必须保留 base 的值",
                100, config.getSession().getIdleStartTimeS());
        assertEquals(300, config.getSession().getIdleKickoutTimeS());
    }

    @Test
    public void emptyMergedMapYieldsFieldDefaults() {
        EngineConfigYaml config = YamlHelper.bind(YamlHelper.deepMerge(null, null), EngineConfigYaml.class);

        assertNotNull(config);
        assertEquals("没有任何配置时必须落到字段初值", 61234, config.getTcpServerPort());
        assertNotNull("嵌套配置对象也要有默认实例，否则读它的 getter 会 NPE", config.getSession());
    }

    /**
     * 未知键 → <b>绑定直接失败</b>（2026-10-26 由"容忍 + 告警"改为失败，用户拍板不再考虑旧部署兼容）。
     * <p>
     * 判据：配置里出现 POJO 上没有的键，只有两种可能 —— 拼错了，或放错了组件。
     * 两者都是配置错误；"告警"在真实部署里等价于没有（日志淹没后症状是"改了配置没反应"）。
     * <p>
     * 断言的是抛出的消息里带着那个键与<b>该层的合法键</b> —— 后者才是修配置时真正需要的东西。
     * 不用 {@code Assert.assertThrows}：本模块 junit 钉在 4.12（那个 API 是 4.13 才有的），
     * 用了会在 {@code mvn package} 时编译失败（见 {@code copilot-instructions.md} §六·二）。
     */
    @Test
    public void unknownKeyFailsBindingWithTheKeyAndLegalNames() {
        Map<String, Object> values = map("resourceUrl", "jdbc:mysql://x/y");

        String message = bindFailureMessage(values);

        assertTrue("报错必须点名那个键，实际：" + message, message.contains("resourceUrl"));
        assertTrue("报错必须给出该层的合法键（否则改配置还得去翻代码），实际：" + message,
                message.contains("tcpServerPort"));
    }

    @Test
    public void missingFileIsReportedAsNotConfigured() {
        assertNull("文件不存在 = 这一层没配，返回 null 让调用方回退默认值",
                YamlHelper.loadYamlMap("target/definitely-not-exists-" + System.nanoTime() + ".yaml"));
    }

    @Test
    public void classpathResourceIsLoaded() {
        Map<String, Object> map = YamlHelper.loadYamlMap(
                YamlHelper.CLASSPATH_PREFIX + "config/engine.yaml");

        assertNotNull("classpath: 前缀要能从 jar/classes 里读配置", map);
        assertTrue("读到的应是 engine.yaml 的内容，实际键：" + map.keySet(), map.containsKey("tcpServerPort"));
    }

    @Test
    public void missingClasspathResourceIsReportedAsNotConfigured() {
        assertNull("classpath 资源不存在与文件不存在同义：这一层没配",
                YamlHelper.loadYamlMap(YamlHelper.CLASSPATH_PREFIX + "no-such-" + System.nanoTime() + ".yaml"));
    }

    private static Map<String, Object> map(String key, Object value) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(key, value);
        return map;
    }

    /**
     * 绑定必须失败，返回异常消息。
     * <p>
     * 手写 try/catch 而不用 {@code Assert.assertThrows}：本模块 junit 钉在 4.12。
     */
    private static String bindFailureMessage(Map<String, Object> values) {
        try {
            YamlHelper.bind(values, EngineConfigYaml.class);
        } catch (IllegalStateException expected) {
            return expected.getMessage();
        }
        throw new AssertionError("未知键必须让绑定失败，但 bind 正常返回了：" + values.keySet());
    }
}
