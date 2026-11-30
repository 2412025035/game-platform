package com.zyd.game.engine.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Test;

import com.zyd.game.engine.config.EngineConfigYaml;

/**
 * {@link YamlHelper#unknownKeys} 的<b>递归</b>行为：嵌套键拼错也必须被查出来。
 * <p>
 * <b>为什么需要这组用例</b>（2026-10-26）：原实现只比顶层 {@code values.keySet()}，
 * 于是嵌套键拼错<b>一个字都不提示</b>。实例都是现实里会发生的：
 * <ul>
 *   <li>{@code transportEngines[0].port} 写成 {@code prot} —— 而 {@code port} 是
 *       {@code Integer}（漏写 = 配置错误、显式 0 = 让 OS 分配），两者语义不同，
 *       静默取默认值的后果是"服务端起在客户端连不上的端口"；</li>
 *   <li>{@code transportEngines[0].tls.certFile} 写成 {@code certFiel} ——
 *       {@code tls} 段写了就是要加密，而这个笔误让"配了证书"与"没配"在绑定结果上无法区分。</li>
 * </ul>
 * <b>为什么断言返回值而不是日志</b>：本仓库测试树没有日志捕获设施
 * （{@code slf4j-simple} 在初始化时就抓住了 {@code System.err}，事后换流无效），
 * 所以 {@code unknownKeys} 被抽成纯函数，用例直接断言它；
 * "绑定会不会失败"由 {@code YamlHelperTest.unknownKeyFailsBindingWithTheKeyAndLegalNames} 守住。
 * <p>
 * <b>两侧口径</b>：actor 侧的 {@code ActorRuntimeConfigParser} 与 engine 侧的
 * {@link YamlHelper#bind} 现在<b>都是启动失败</b>（2026-10-26 统一，用户拍板不再考虑旧部署兼容）。
 */
public class YamlHelperUnknownKeyTest {

    @Test
    public void topLevelTypoIsReported() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("tcpServerProt", 7000);

        Map<String, Set<String>> unknown = YamlHelper.unknownKeys(values, EngineConfigYaml.class);

        assertEquals("顶层笔误必须报出（这是原实现就有的行为，守住不回退）",
                Set.of("tcpServerProt"), unknown.keySet());
    }

    @Test
    public void nestedMapTypoIsReportedWithPath() {
        Map<String, Object> session = new LinkedHashMap<>();
        session.put("idleKickoutTimeSS", 300);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("session", session);

        Map<String, Set<String>> unknown = YamlHelper.unknownKeys(values, EngineConfigYaml.class);

        assertEquals("嵌套映射里的笔误必须报出，并带上父路径",
                Set.of("session.idleKickoutTimeSS"), unknown.keySet());
    }

    @Test
    public void listElementTypoIsReportedWithIndex() {
        Map<String, Object> endpoint = new LinkedHashMap<>();
        endpoint.put("className", "com.zyd.game.engine.transport.tcp.TCPNettyEngine");
        endpoint.put("prot", 7000);
        List<Object> endpoints = new ArrayList<>();
        endpoints.add(endpoint);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("transportEngines", endpoints);

        Map<String, Set<String>> unknown = YamlHelper.unknownKeys(values, EngineConfigYaml.class);

        assertEquals("列表元素的键也必须查（元素类型取自泛型实参），路径带下标",
                Set.of("transportEngines[0].prot"), unknown.keySet());
    }

    @Test
    public void secondLevelNestedTypoIsReported() {
        Map<String, Object> tls = new LinkedHashMap<>();
        tls.put("certFile", "server.crt");
        tls.put("certFiel", "typo.crt");
        Map<String, Object> endpoint = new LinkedHashMap<>();
        endpoint.put("className", "com.zyd.game.engine.transport.tcp.TCPNettyEngine");
        endpoint.put("port", 7000);
        endpoint.put("tls", tls);
        List<Object> endpoints = new ArrayList<>();
        endpoints.add(endpoint);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("transportEngines", endpoints);

        Map<String, Set<String>> unknown = YamlHelper.unknownKeys(values, EngineConfigYaml.class);

        assertEquals("列表元素里的嵌套映射也要下钻（tls 这一段）",
                Set.of("transportEngines[0].tls.certFiel"), unknown.keySet());
    }

    @Test
    public void validNestedConfigurationReportsNothing() {
        Map<String, Object> tls = new LinkedHashMap<>();
        tls.put("certFile", "server.crt");
        tls.put("keyFile", "server.key");
        Map<String, Object> endpoint = new LinkedHashMap<>();
        endpoint.put("className", "com.zyd.game.engine.transport.tcp.TCPNettyEngine");
        endpoint.put("port", 7000);
        endpoint.put("tls", tls);
        List<Object> endpoints = new ArrayList<>();
        endpoints.add(endpoint);
        Map<String, Object> session = new LinkedHashMap<>();
        session.put("idleStartTimeS", 100);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("host", "0.0.0.0");
        values.put("session", session);
        values.put("transportEngines", endpoints);

        Map<String, Set<String>> unknown = YamlHelper.unknownKeys(values, EngineConfigYaml.class);

        assertTrue("合法配置不得误报，否则这条告警会被当成噪音忽略掉。实际：" + unknown,
                unknown.isEmpty());
    }

    @Test
    public void mapTypedFieldIsNotDescended() {
        // 声明成 Map 的字段：键由用户定义，不是配置项。硬去比对会把每一个用户键都报成"未知"。
        Map<String, Object> userKeys = new LinkedHashMap<>();
        userKeys.put("anythingGoes", 1);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("extras", userKeys);

        Map<String, Set<String>> unknown = YamlHelper.unknownKeys(values, MapFieldFixture.class);

        assertTrue("Map 字段的内容不参与未知键判定。实际：" + unknown, unknown.isEmpty());
    }

    /** 测试样例：只有一个 {@code Map} 字段，用来守住"不往 Map 里下钻"。 */
    public static class MapFieldFixture {
        private Map<String, Object> extras;

        public Map<String, Object> getExtras() {
            return extras;
        }

        public void setExtras(Map<String, Object> extras) {
            this.extras = extras;
        }
    }
}
