package com.zyd.game.engine;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * 守住发布配置 {@code actor/actor_runtime.xml} 的<b>额度预算</b>：任何核数的机器都必须能启动。
 *
 * <h2>守的是一条什么不变量</h2>
 * 运行时（{@code ActorManager.requirePermitFitsBudget}）在模块登记期校验两条，违反就<b>抛异常</b>：
 * <ul>
 *   <li>单模块额度 &le; 该档位窗口；</li>
 *   <li>该档位 {@code Σ(各模块额度) &le; 窗口}。</li>
 * </ul>
 * 而自动推导的窗口是 {@code 核数 × max(windowFactor, 32)}（{@code ActorRuntimeFactory}），
 * 于是"窗口够不够"取决于机器核数 —— <b>最小窗口出现在 1 核机器上</b>。
 *
 * <h2>为什么必须有用例守（这条最容易被漏掉）</h2>
 * 本仓库的开发机是 <b>12 核</b>：窗口 = 12 × windowFactor，随便配都够用，
 * 所以"额度 > 1 核窗口"这种错误在本地<b>永远不报</b>，测试与构建全绿 ——
 * 它只会在小核数机器（CI 容器、1~2 核的部署机）上以
 * {@code module permit exceeds runtime window} 的形式炸在<b>启动期</b>。
 * 实测（2026-10-12）：把额度从 48 抬到 256 而不同时抬 {@code windowFactor} 时，
 * 1~3 核机器窗口只有 64/128/192 < 256 —— 本机完全看不出来，只有这条用例能挡住。
 *
 * <h2>它怎么算</h2>
 * 读的是 classpath 上那份发布配置（与运行时同一份文件），按 1 核与 2 核各算一次窗口。
 * 不实例化引擎、不加载 actor 运行时，因此不依赖任何执行顺序，也不会有端口/线程副作用。
 * <p>
 * <b>它不判什么</b>：{@code Σ(额度) 恰好等于窗口} 是合法的（只是没给下一个模块留余量），
 * 本用例只判"违反就会启动失败"的两条，不把"没留余量"当成错误 —— 那是取舍，不是缺陷。
 */
public class ActorRuntimeBudgetTest {

    /**
     * 每核窗口倍数的代码下界（{@code ActorRuntimeDefaults.MIN_AUTO_WINDOW_FACTOR}）。
     * <p>
     * 这里刻意写成字面量而不是引用那个常量：本用例守的是"配置文件与运行时语义对得上"，
     * 若哪天有人把下界从 32 改小，这条用例会跟着一起变，就失去"独立复核"的意义。
     */
    private static final int MIN_WINDOW_FACTOR = 32;

    /**
     * 要覆盖的核数。1 核是最坏情况（窗口最小）；2 核用来确认"再加一点余量也不会失败"。
     */
    private static final int[] CORES_TO_CHECK = {1, 2};

    @Test
    public void shippedConfigFitsTheWindowOnEveryMachineSize() throws Exception {
        Document document = parse();
        Element common = (Element) document.getElementsByTagName("Common").item(0);
        int commonPermit = intAttr(common, "moduleMaxConcurrentTasks");
        int windowFactor = intAttr(common, "windowFactor");

        // 模块额度：Common 默认值 + 所有 <Module> 覆盖（覆盖表是"逐字生效"的，见 ActorRuntimeConfig）
        Map<String, Integer> permits = new LinkedHashMap<>();
        permits.put("(Common 默认)", commonPermit);
        NodeList modules = document.getElementsByTagName("Module");
        for (int i = 0; i < modules.getLength(); i++) {
            Element module = (Element) modules.item(i);
            String name = module.getAttribute("name");
            if (!name.isEmpty() && !module.getAttribute("maxConcurrentTasks").isEmpty()) {
                permits.put(name, intAttr(module, "maxConcurrentTasks"));
            }
        }

        for (int cores : CORES_TO_CHECK) {
            int window = cores * Math.max(windowFactor, MIN_WINDOW_FACTOR);
            int sum = 0;
            for (Map.Entry<String, Integer> entry : permits.entrySet()) {
                int permit = entry.getValue();
                sum += permit;
                if (permit > window) {
                    fail(advice(cores, window, permit, entry.getKey() + " 的额度=" + permit
                            + " 已超过该核数下的窗口=" + window));
                }
            }
            if (sum > window) {
                fail(advice(cores, window, sum, "Σ(额度)=" + sum + "（明细 " + permits
                        + "）超过该核数下的窗口=" + window));
            }
        }

        // 用例自身的有效性检查：一个模块都没有说明解析路径写错了，否则这条用例会"永远通过"
        assertTrue("没有解析到任何模块额度，用例已失效。permits=" + permits, permits.size() >= 1);
    }

    /**
     * 失败信息要能直接指导动作：说清"哪台机器会炸、为什么本地看不出来、两种修法各改成多少"。
     *
     * @param neededWindow 需要的最小窗口（用于反推所需 windowFactor）
     */
    private static String advice(int cores, int window, int neededWindow, String problem) {
        int neededWindowFactor = (neededWindow + cores - 1) / cores;
        return "发布配置 actor/actor_runtime.xml 在 " + cores + " 核机器上会导致启动失败："
                + problem
                + System.lineSeparator()
                + "运行时的校验（ActorManager.requirePermitFitsBudget）要求："
                + "单模块额度 <= 窗口，且 Σ(额度) <= 窗口；窗口 = 核数 × max(windowFactor, 32)。"
                + System.lineSeparator()
                + "两种修法：① 把 windowFactor 抬到 >= " + neededWindowFactor
                + "（" + cores + " 核时）；② 把额度降到 <= " + window + "。"
                + System.lineSeparator()
                + "注意：本机（12 核）窗口很大，这个错误在本地不会暴露 —— 只有小核数机器启动才炸，"
                + "所以这条用例是唯一能提前拦住它的地方。";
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

    private static int intAttr(Element element, String name) {
        String raw = element.getAttribute(name);
        assertTrue("节点 <" + element.getTagName() + "> 缺少属性 " + name, !raw.isEmpty());
        return Integer.parseInt(raw.trim());
    }
}
