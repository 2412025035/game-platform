package com.zyd.game.engine;

import org.junit.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 守住发布配置 {@code actor/actor_runtime.xml} 在<b>任何核数的机器上都可启动</b>。
 *
 * <h2>新形态（2026-12-10）下要守的三条</h2>
 * <ul>
 *   <li>三个 lane 必须齐全，且每个 lane 恰好写一个窗口来源（{@code window} 或 {@code windowFactor}）；</li>
 *   <li>{@code window >= 1}、{@code windowFactor >= 1}（0 会让该 lane 的窗口退化、所有消息永久阻塞）；</li>
 *   <li>若声明了 {@code <Type cap>}，cap 必须 &gt;= 1（登记期还会校验 Σcap ≤ 所属 lane 窗口，
 *       但类型到 lane 的映射在代码里，XML 侧只能验到下限）。</li>
 * </ul>
 *
 * <h2>为什么必须有用例守</h2>
 * 本仓库开发机是 12 核，窗口很大，配置写错在本地不会暴露；它只会在小核数机器
 * （CI 容器、1~2 核部署机）上以启动失败的形式炸。这条用例在 1 核与 2 核下各算一次窗口，
 * 把"本地看不出来"的那类错误提前挡住。
 *
 * <p>它只解析 XML，不实例化引擎，因此不依赖执行顺序，也没有端口/线程副作用。
 */
public class ActorRuntimeBudgetTest {

    private static final int[] CORES_TO_CHECK = {1, 2};

    @Test
    public void shippedConfigDeclaresEveryLaneWithAValidWindow() throws Exception {
        Document document = parse();
        NodeList lanes = document.getElementsByTagName("Lane");
        assertTrue("发布配置必须声明至少三个 <Lane>，实际=" + lanes.getLength(), lanes.getLength() >= 3);

        List<String> names = new ArrayList<>();
        for (int i = 0; i < lanes.getLength(); i++) {
            Element lane = (Element) lanes.item(i);
            String name = lane.getAttribute("name");
            assertTrue("每个 <Lane> 必须有 name", !name.isEmpty());
            names.add(name);

            String rawWindow = lane.getAttribute("window").trim();
            String rawFactor = lane.getAttribute("windowFactor").trim();
            assertTrue("<Lane name=" + name + "> 必须恰好写一个窗口来源（window 或 windowFactor）",
                    rawWindow.isEmpty() != rawFactor.isEmpty());

            int explicitWindow = rawWindow.isEmpty() ? 0 : Integer.parseInt(rawWindow);
            int factor = rawFactor.isEmpty() ? 0 : Integer.parseInt(rawFactor);
            if (!rawWindow.isEmpty()) {
                assertTrue("<Lane name=" + name + "> 的 window 必须 >= 1，实际=" + explicitWindow,
                        explicitWindow >= 1);
            }
            if (!rawFactor.isEmpty()) {
                assertTrue("<Lane name=" + name + "> 的 windowFactor 必须 >= 1，实际=" + factor,
                        factor >= 1);
                for (int cores : CORES_TO_CHECK) {
                    int window = cores * factor;
                    if (window < 1) {
                        fail("发布配置在 " + cores + " 核机器上会让 lane " + name
                                + " 的窗口退化为 0（windowFactor=" + factor + "）");
                    }
                }
            }
        }
        assertTrue("CRITICAL / NORMAL / BEST_EFFORT 三个 lane 必须齐全，实际=" + names,
                names.contains("CRITICAL") && names.contains("NORMAL") && names.contains("BEST_EFFORT"));

        NodeList types = document.getElementsByTagName("Type");
        for (int i = 0; i < types.getLength(); i++) {
            Element type = (Element) types.item(i);
            String name = type.getAttribute("name");
            assertTrue("每个 <Type> 必须有 name", !name.isEmpty());
            String rawCap = type.getAttribute("cap").trim();
            assertTrue("<Type name=" + name + "> 必须写 cap", !rawCap.isEmpty());
            assertTrue("<Type name=" + name + "> 的 cap 必须 >= 1，实际=" + rawCap,
                    Integer.parseInt(rawCap) >= 1);
        }
    }

    private static Document parse() throws Exception {
        File config = new File("src/main/resources/actor/actor_runtime.xml");
        if (!config.isFile()) {
            // 用工作目录兜底：用例可能在模块目录或聚合根目录下跑
            config = new File("engine/src/main/resources/actor/actor_runtime.xml");
        }
        assertTrue("找不到发布配置：src/main/resources/actor/actor_runtime.xml（工作目录="
                + new File("").getAbsolutePath() + "）", config.isFile());
        return DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(config);
    }
}
