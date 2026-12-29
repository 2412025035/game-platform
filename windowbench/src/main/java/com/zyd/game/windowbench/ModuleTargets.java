package com.zyd.game.windowbench;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * "要对哪些模块做额度建议"的清单（{@code advise} 命令的输入），XML 格式。
 *
 * <h2>为什么要一个文件而不是命令行参数</h2>
 * 一次建议需要每个模块三样东西：模块名、目标到达率、驱动它的适配器。写成
 * {@code --module.example_user.qps=12000} 这类参数表会又长又难校验；而这份清单本身是
 * <b>要留底、要评审</b>的东西（它决定了给哪个模块多少资源），适合放在版本化文件里，
 * 与 {@code scenarios/} 下的场景文件同一套思路。
 *
 * <h2>格式</h2>
 * <pre>{@code
 * <Modules totalQps="20000" safety="25" window="512" permits="1,4,16,64,0">
 *   <!-- name=模块名（必须与模块入口登记的一致）；qps=目标到达率（消息/秒） -->
 *   <Module name="example_user" qps="12000" adapterClass="com....MyActorLoad"/>
 *   <Module name="example_team" qps="6000"  adapterClass="com....MyActorLoad"/>
 *   <!-- 不写 adapterClass/adapterSource = 用内置模拟负载（演练/自检用） -->
 *   <Module name="windowbench" qps="2000"/>
 * </Modules>
 * }</pre>
 *
 * <h2>规则（都会在加载期直接失败）</h2>
 * <ul>
 *   <li>{@code name} 必填且唯一 —— 同名会让"给谁建议"变得有歧义；</li>
 *   <li>{@code qps} 可写在模块上，也可省掉并靠 {@code totalQps} 均分；
 *       想表达"这个模块占 30% 流量"就写 {@code weight="0.3"}；</li>
 *   <li>{@code totalQps} 必填且 &gt; 0：没有目标总速率就算不出所需额度；</li>
 *   <li>至少一个 {@code <Module>}；{@code permits} / {@code window} / {@code safety} 可全局给，
 *       也可单模块覆盖。</li>
 * </ul>
 */
public final class ModuleTargets {

    /**
     * 单个被测模块的输入。
     *
     * @param name         模块名（与模块入口登记的一致，进 {@code <Module name="..."/>}）
     * @param targetQps    该模块的目标到达率（消息/秒）；由 {@code qps} 或 {@code weight × totalQps} 得出
     * @param adapterClass 驱动它的适配器类名；空表示用内置模拟负载
     * @param adapterSource 驱动它的适配器源码路径；空表示不用
     * @param window       单模块扫描用的并发窗口（可单独覆盖）
     * @param permits      单模块扫描的额度档位
     */
    public record Target(String name, int targetQps, String adapterClass, String adapterSource,
                         int window, int[] permits) {
        /**
         * 是否需要分档扫描额度。
         */
        public boolean scansPermits() {
            return permits.length > 1;
        }
    }

    /** 默认扫描档位：覆盖"明显不足 → 充裕 → 不限制"。 */
    public static final int[] DEFAULT_PERMITS = {1, 4, 16, 64, 0};

    private final int totalQps;
    private final int safetyPercent;
    private final String windowFallback;
    private final List<Target> targets;

    private ModuleTargets(int totalQps, int safetyPercent, String windowFallback, List<Target> targets) {
        this.totalQps = totalQps;
        this.safetyPercent = safetyPercent;
        this.windowFallback = windowFallback;
        this.targets = List.copyOf(targets);
    }

    /**
     * 总目标速率（所有模块之和，消息/秒）。
     */
    public int totalQps() {
        return totalQps;
    }

    /**
     * 安全余量百分比（建议额度 = 理论值 × (1 + 余量)）。
     */
    public int safetyPercent() {
        return safetyPercent;
    }

    /**
     * 是否由清单显式指定了窗口（空表示用命令行的 {@code --window}）。
     */
    public String window() {
        return windowFallback;
    }

    /**
     * 被测模块清单（按文件里的声明顺序）。
     */
    public List<Target> targets() {
        return targets;
    }

    /**
     * 从文件加载。
     */
    public static ModuleTargets load(Path file) throws IOException {
        try (InputStream input = Files.newInputStream(file)) {
            return parse(input);
        }
    }

    /**
     * 从 XML 流解析（不关闭流，由调用方负责）。
     *
     * @throws IllegalStateException 结构或语义不合法时
     */
    static ModuleTargets parse(InputStream input) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            // 禁 DOCTYPE / 外部实体：输入是本地文件，但它同样会被拷来拷去，没有理由留 XXE 面。
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            DocumentBuilder builder = factory.newDocumentBuilder();
            Document document = builder.parse(input);
            Element root = document.getDocumentElement();
            if (root == null || !"Modules".equals(root.getTagName())) {
                throw new IllegalStateException("模块清单根节点必须是 <Modules>，实际是: "
                        + (root == null ? "(空)" : root.getTagName()));
            }

            int totalQps = intAttr(root, "totalQps", 0);
            if (totalQps <= 0) {
                throw new IllegalStateException(
                        "<Modules totalQps=\"...\"> 必填且 > 0：没有目标总速率就算不出所需额度（"
                                + "它来自业务埋点/线上统计，不是压测端能猜的）");
            }
            int safety = intAttr(root, "safety", 25);
            if (safety < 0) {
                throw new IllegalStateException("<Modules safety=\"...\"> 不能为负: " + safety);
            }
            String windowFallback = root.getAttribute("window").trim();

            List<Target> targets = new ArrayList<>();
            Set<String> names = new LinkedHashSet<>();
            NodeList children = root.getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                Node child = children.item(i);
                if (child.getNodeType() != Node.ELEMENT_NODE || !"Module".equals(child.getNodeName())) {
                    continue;
                }
                Element element = (Element) child;
                String name = element.getAttribute("name").trim();
                if (name.isEmpty()) {
                    throw new IllegalStateException("<Module> 缺少 name 属性（必须与模块入口登记的模块名一致）");
                }
                if (!names.add(name)) {
                    throw new IllegalStateException("模块清单里重复声明了模块: " + name);
                }
                targets.add(new Target(
                        name,
                        resolveQps(element, name, totalQps),
                        blankToNull(element.getAttribute("adapterClass")),
                        blankToNull(element.getAttribute("adapterSource")),
                        resolveWindow(element, windowFallback, name),
                        resolvePermits(element, root)));
            }
            if (targets.isEmpty()) {
                throw new IllegalStateException("模块清单里一个 <Module> 都没有：没有要建议的对象");
            }
            return new ModuleTargets(totalQps, safety, windowFallback, targets);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("解析模块清单失败: " + e.getMessage(), e);
        }
    }

    /**
     * 该模块的目标速率：显式 {@code qps} 优先，其次 {@code weight × totalQps}。
     */
    private static int resolveQps(Element element, String name, int totalQps) {
        String qps = element.getAttribute("qps").trim();
        if (!qps.isEmpty()) {
            int value = Integer.parseInt(qps);
            if (value <= 0) {
                throw new IllegalStateException("模块 " + name + " 的 qps 必须 > 0，实际: " + value);
            }
            return value;
        }
        String weight = element.getAttribute("weight").trim();
        if (!weight.isEmpty()) {
            double ratio = Double.parseDouble(weight);
            if (ratio <= 0.0d || ratio > 1.0d) {
                throw new IllegalStateException("模块 " + name + " 的 weight 必须在 (0,1] 内（它是占比），实际: " + weight);
            }
            return Math.max(1, (int) Math.round(totalQps * ratio));
        }
        throw new IllegalStateException("模块 " + name
                + " 既没有 qps 也没有 weight：建议额度必须由目标到达率推出，不能猜");
    }

    private static int resolveWindow(Element element, String windowFallback, String name) {
        String own = element.getAttribute("window").trim();
        String value = own.isEmpty() ? windowFallback : own;
        if (value.isEmpty()) {
            throw new IllegalStateException("模块 " + name
                    + " 没有可用窗口：在 <Modules window=\"...\"> 或该模块的 window 属性里给一个");
        }
        int window = Integer.parseInt(value);
        if (window <= 0) {
            throw new IllegalStateException("模块 " + name + " 的 window 必须 > 0，实际: " + window);
        }
        return window;
    }

    private static int[] resolvePermits(Element element, Element root) {
        String raw = element.getAttribute("permits").trim();
        if (raw.isEmpty()) {
            raw = root.getAttribute("permits").trim();
        }
        if (raw.isEmpty()) {
            return DEFAULT_PERMITS.clone();
        }
        String[] parts = raw.split(",");
        int[] values = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            values[i] = Integer.parseInt(parts[i].trim());
            if (values[i] < 0) {
                throw new IllegalStateException("permits 里不能有负数额度: " + raw);
            }
        }
        return values;
    }

    private static int intAttr(Element element, String name, int defaultValue) {
        String value = element.getAttribute(name).trim();
        return value.isEmpty() ? defaultValue : Integer.parseInt(value);
    }

    private static String blankToNull(String value) {
        return value == null || value.trim().isEmpty() ? null : value.trim();
    }
}
