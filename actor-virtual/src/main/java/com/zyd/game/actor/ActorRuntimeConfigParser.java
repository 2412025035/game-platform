package com.zyd.game.actor;

import com.zyd.game.actor.ActorRuntimeConfig.LaneConfig;
import com.zyd.game.actor.ActorRuntimeConfig.SharedConfig;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static com.zyd.game.actor.ActorRuntimeConfig.LANE_ELEMENT;
import static com.zyd.game.actor.ActorRuntimeConfig.LIFECYCLE_ATTR;
import static com.zyd.game.actor.ActorRuntimeConfig.TYPE_ELEMENT;

/**
 * {@code actor_runtime.xml} → {@link ActorRuntimeConfig} 的<b>解析器</b>（包内可见，不是对外 API）。
 * <p>
 * 本类<b>只产出</b>配置对象，不持有任何状态、不缓存单例（单例在
 * {@code ActorRuntimeConfig.SharedConfig}）。默认值与哨兵值仍放在 {@code SharedConfig}：
 * 它们同时被模型侧与解析侧使用，复制一份必然漂移。
 *
 * <h2>校验一律快速失败</h2>
 * 缺失关键节点、数值无法解析、语义非法（{@code window < 1}、{@code windowFactor < 1}、
 * {@code <Lane>} 缺 name / 名字不是合法 lane / {@code window} 与 {@code windowFactor}
 * 同时出现或都缺、{@code <Type>} 缺 name 或 cap &lt; 1、同名 lane / type 重复声明）、
 * <b>写错的节点名或属性名</b>都直接抛异常：带着「以为配了其实没生效」的配置启动，
 * 排查成本远高于启动失败。
 * <p>
 * <b>唯一的两处例外</b>是 {@code lifecycle} / {@code recycleTrigger} 写了不认识的枚举名 ——
 * 那只会让回收不生效、不会让 runtime 停摆，所以回退到默认值并打 WARN（回退必须可见）。
 *
 * <h2>线程与调用时机</h2>
 * 只在类初始化（{@code ActorRuntimeConfig.SharedConfig}）或单测里调用；不持有锁、无可变静态状态。
 */
final class ActorRuntimeConfigParser {

    /**
     * 每个节点允许出现的属性名。<b>这张表是「配了没生效」的唯一防线</b>。
     * <p>
     * 为什么必须有它：DOM 的 {@code getAttribute("windowFactor")} 在属性不存在时返回<b>空串</b>，
     * 而 {@code getIntAttr} 把空串当「没配」回退默认值。于是 {@code windowFctor="384"} 这种笔误
     * 的结果是「配置里明明写着 384，引擎读到的却是默认值」—— 行为完全正常，日志里也没有任何痕迹。
     * <p>
     * 与读取点的一致性由用例守住（{@code ActorRuntimeConfigUnknownKeyTest} 冻结了这张表）：
     * 表里多登记一个名字，等于给一个没人读的键开了口子；少登记一个，合法配置会启动失败。
     */
    static final Map<String, Set<String>> ALLOWED_ATTRIBUTES = allowedAttributes();

    /**
     * 启用「候选名以它结尾」这条包含判据的最短键名长度。
     * <p>
     * 取 8 的理由：{@code maxConcurrentTasks} 这类长名要能命中包含判据，
     * 而 {@code name}（4）/ {@code size}（4）这类短碎片不该因为「恰好是某个长名的后缀」而乱提示。
     */
    private static final int MIN_SUFFIX_SUGGESTION_LENGTH = 8;

    /**
     * {@code <Lane>} 允许的属性（Phase 2 精简后只剩 5 个业务旋钮）。
     * <p>
     * 原先的 {@code minWindowFactor} 与 8 个回收微调属性从配置面移除：它们描述框架内部调度细节，
     * 靠内置默认值已足够，暴露给运维只会增加「配了不知道有没有生效」的面。写它们现在会按未知属性
     * <b>启动期失败</b>，而不是静默忽略。
     * <p>
     * {@code lane} 属性刻意不在任何白名单里：lane 只能由代码声明，配置不能改语义。
     */
    private static Set<String> laneAttributes() {
        return Set.of(
                "name",
                "window",
                "windowFactor",
                "maxMessagesPerSchedule",
                "mailboxCapacity",
                LIFECYCLE_ATTR
        );
    }

    private static Map<String, Set<String>> allowedAttributes() {
        Map<String, Set<String>> allowed = new LinkedHashMap<>();
        allowed.put("ActorRuntimeConfig", Set.of());
        allowed.put("Common", Set.of("readyQueueCapacity"));
        allowed.put(LANE_ELEMENT, laneAttributes());
        allowed.put(TYPE_ELEMENT, Set.of("name", "cap"));
        return allowed;
    }

    private ActorRuntimeConfigParser() {
    }

    /**
     * 解析一份配置 XML。
     * <p>
     * 单独暴露成方法（而不是把 DOM 代码塞在加载流程里）的唯一目的是<b>可测</b>：
     * 解析规则里有大量「必须失败」的语义校验，而单例只能加载 classpath 上那一份文件。
     *
     * @param inputStream 配置 XML 流（本方法不关闭它，由调用方负责）
     * @throws Exception XML 解析失败或语义校验不通过时
     */
    static ActorRuntimeConfig parse(InputStream inputStream) throws Exception {
        return parse(inputStream, LaneRegistry.defaultRegistry());
    }

    /**
     * 用指定的登记表解析（<b>单测专用</b>）。
     * <p>
     * 为什么需要这个重载：验证「自定义 lane 能被配置接受 / 缺配置会被点名」必须在
     * 一个<b>不影响进程内全局登记表</b>的实例上做 —— 全局表一旦被冻结就无法复位，
     * 而同一 JVM 里别的用例已经加载过配置（surefire 默认复用 JVM）。
     * 用临时登记表，测试之间互不污染。
     *
     * @param inputStream 配置 XML 流（本方法不关闭它，由调用方负责）
     * @param registry    本次解析使用的 lane 登记表
     * @throws Exception XML 解析失败或语义校验不通过时
     */
    static ActorRuntimeConfig parse(InputStream inputStream, LaneRegistry registry) throws Exception {
        // 先冻结再校验集合：否则「校验通过之后又有人 define 了一个 lane」会让配置与实际池子不一致。
        // 冻结的代价是顺序约束（define 必须早于配置加载），收益是「池子集合」只有一个时刻可写。
        registry.freeze();
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        secureFactory(factory);
        DocumentBuilder builder = factory.newDocumentBuilder();
        Document document = builder.parse(inputStream);
        Element root = document.getDocumentElement();
        if (root == null || !"ActorRuntimeConfig".equals(root.getTagName())) {
            throw new IllegalStateException("Invalid actor runtime config root, expected ActorRuntimeConfig");
        }

        // 先查结构再取节点：若用户把 <Common> 拼成 <Commom>，前者报「Unknown node <Commom>,
        // did you mean Common?」，后者若先报「缺节点」会把人引向「我明明写了 Common」。
        validateStructure(root);

        Element commonElement = optionalChild(root, "Common");
        int readyQueueCapacity = commonElement == null
                ? SharedConfig.DEFAULT_READY_QUEUE_CAPACITY
                : getIntAttr(commonElement, "readyQueueCapacity", SharedConfig.DEFAULT_READY_QUEUE_CAPACITY);

        Map<ActorLane, LaneConfig> lanes = readLanes(root, registry);
        Map<String, Integer> typeCaps = readTypeCaps(root);

        return new ActorRuntimeConfig(readyQueueCapacity, lanes, typeCaps);
    }

    /**
     * 读取全部 {@code <Lane>}。<b>配置里的 lane 集合必须与已登记的 lane 集合完全一致</b>：
     * 缺一个就失败 ——「缺 lane 容量」在运行期的表现是那个 lane 的窗口变成 0、所有消息永久阻塞，
     * 比启动失败难查得多；多一个也失败 —— 那说明配置写了个没人登记的 lane 名（多半是笔误），
     * 静默忽略会让「我明明配了 MAIL」与「MAIL 实际没生效」同时成立。
     */
    private static Map<ActorLane, LaneConfig> readLanes(Element root, LaneRegistry registry) {
        Map<ActorLane, LaneConfig> lanes = new LinkedHashMap<>();
        NodeList children = root.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child.getNodeType() != Node.ELEMENT_NODE || !LANE_ELEMENT.equals(child.getNodeName())) {
                continue;
            }
            Element element = (Element) child;
            String rawName = element.getAttribute("name").trim();
            if (rawName.isEmpty()) {
                throw new IllegalStateException("Invalid <Lane> without name attribute, known=" + laneNames(registry));
            }
            ActorLane lane = validateLaneName(rawName, registry);
            LaneConfig config = readLaneConfig(element, lane);
            if (lanes.putIfAbsent(lane, config) != null) {
                throw new IllegalStateException(
                        "Duplicate <Lane name=\"" + rawName + "\">: only the first one is read, the rest would be "
                                + "silently ignored (第 2 份不会生效)");
            }
        }
        List<ActorLane> registered = registry.registered();
        if (lanes.size() != registered.size()) {
            Set<String> missing = new TreeSet<>();
            for (ActorLane lane : registered) {
                if (!lanes.containsKey(lane)) {
                    missing.add(lane.name());
                }
            }
            throw new IllegalStateException(
                    "Missing <Lane> configuration for " + missing + ", registered=" + laneNames(registry)
                            + "。每个已登记的 lane 都必须声明窗口来源（window 或 windowFactor），"
                            + "否则该 lane 的窗口会退化为 0、所有消息永久阻塞。"
                            + "若这个 lane 是你新加的，配置里补一段 "
                            + "<Lane name=\"" + missing.iterator().next() + "\" window=\"...\"/>");
        }
        return lanes;
    }

    /**
     * 校验 lane 名。未知名字直接失败并给出候选名 —— 静默回落 {@code NORMAL} 会让
     * 「我配了 CRITICAL，结果消息进了 NORMAL」这种事故完全没有痕迹。
     *
     * @throws IllegalStateException 名字不是已登记 lane 的名字
     */
    static ActorLane validateLaneName(String rawName) {
        return validateLaneName(rawName, LaneRegistry.defaultRegistry());
    }

    static ActorLane validateLaneName(String rawName, LaneRegistry registry) {
        ActorLane lane = registry.byName(rawName);
        if (lane != null) {
            return lane;
        }
        Set<String> known = laneNames(registry);
        throw new IllegalStateException(
                "Unknown actor lane: " + rawName + ", registered=" + known
                        + suggestion(known, rawName)
                        + " (lane 名必须是已登记的名字；未知名字不会回落到 NORMAL。"
                        + "自定义 lane 需要先在代码里 ActorLane.define(...) 登记)");
    }

    private static Set<String> laneNames(LaneRegistry registry) {
        return registry.names();
    }

    private static LaneConfig readLaneConfig(Element element, ActorLane lane) {
        String rawWindow = element.getAttribute("window").trim();
        String rawFactor = element.getAttribute("windowFactor").trim();
        validateWindowSource(lane, rawWindow, rawFactor);
        int window = rawWindow.isEmpty()
                ? SharedConfig.AUTO_MAX_CONCURRENT_TASKS
                : Integer.parseInt(rawWindow);
        int windowFactor = rawFactor.isEmpty()
                ? SharedConfig.INHERIT_WINDOW_FACTOR
                : Integer.parseInt(rawFactor);
        if (!rawWindow.isEmpty() && window < 1) {
            throw new IllegalStateException(
                    "Invalid <Lane name=\"" + lane.name() + "\"> window, expected >= 1 but was " + window);
        }
        if (!rawFactor.isEmpty()) {
            validateWindowFactor(windowFactor);
        }
        int maxMessagesPerSchedule = getIntAttr(element, "maxMessagesPerSchedule", SharedConfig.DEFAULT_MAX_MESSAGES_PER_SCHEDULE);
        int mailboxCapacity = getIntAttr(element, "mailboxCapacity", SharedConfig.DEFAULT_MAILBOX_CAPACITY);
        ActorLifecyclePolicy lifecycle = readLifecyclePreset(element, lane);
        return new LaneConfig(
                window,
                windowFactor,
                SharedConfig.INHERIT_WINDOW_FACTOR,
                maxMessagesPerSchedule,
                mailboxCapacity,
                lifecycle,
                SharedConfig.DEFAULT_MAILBOX_RECYCLER_CHECK_MS,
                SharedConfig.DEFAULT_RECYCLE_TRIGGER_PRESET,
                SharedConfig.DEFAULT_RECYCLE_COUNT_TRIGGER_THRESHOLD,
                SharedConfig.DEFAULT_RECYCLE_COUNT_TRIGGER_MIN_GROWTH,
                SharedConfig.DEFAULT_RECYCLE_COUNT_TRIGGER_COOLDOWN_MS,
                SharedConfig.DEFAULT_RECYCLE_PRESSURE_PERMIT_USAGE_PERCENT,
                SharedConfig.DEFAULT_RECYCLE_PRESSURE_READY_QUEUE_USAGE_PERCENT,
                SharedConfig.DEFAULT_RECYCLE_PRESSURE_TRIGGER_COOLDOWN_MS
        );
    }

    /**
     * 校验 {@code window} 与 {@code windowFactor} 恰好二选一。
     * <p>
     * 两者同时存在就必须定义优先级，而「哪个赢」在运维看来永远是谜；两者都缺则窗口为 0。
     * 二选一让「这个 lane 的容量从哪来」是确定的。
     */
    static void validateWindowSource(ActorLane lane, String rawWindow, String rawFactor) {
        boolean hasWindow = !rawWindow.isEmpty();
        boolean hasFactor = !rawFactor.isEmpty();
        if (hasWindow && hasFactor) {
            throw new IllegalStateException(
                    "Invalid <Lane name=\"" + lane.name() + "\">: window 与 windowFactor 必须二选一，"
                            + "实际同时写了 window=" + rawWindow + ", windowFactor=" + rawFactor
                            + "（两者同时存在时「哪个赢」不可预期，所以不允许）");
        }
        if (!hasWindow && !hasFactor) {
            throw new IllegalStateException(
                    "Invalid <Lane name=\"" + lane.name() + "\">: window 与 windowFactor 必须二选一，"
                            + "实际两个都没写（窗口会退化为 0，所有消息永久阻塞）");
        }
    }

    /**
     * 读取可选的 {@code <Type name cap>}。cap 是「该类型在该 lane 内同时执行消息数上限」，
     * 只给实测热点用；没有 {@code <Type>} 的类型走 lane 共享窗口。
     * <p>
     * 缺 name / cap &lt; 1 / 同名重复都直接失败：静默忽略等于没配，
     * 而 cap 为 0 会让该类型所有消息永久阻塞。
     */
    private static Map<String, Integer> readTypeCaps(Element root) {
        Map<String, Integer> caps = new LinkedHashMap<>();
        NodeList children = root.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child.getNodeType() != Node.ELEMENT_NODE || !TYPE_ELEMENT.equals(child.getNodeName())) {
                continue;
            }
            Element element = (Element) child;
            String actorType = element.getAttribute("name").trim();
            if (actorType.isEmpty()) {
                throw new IllegalStateException("Invalid <" + TYPE_ELEMENT + "> without name attribute");
            }
            int cap = getIntAttr(element, "cap", 0);
            validateTypeCap(actorType, cap);
            if (caps.putIfAbsent(actorType, cap) != null) {
                throw new IllegalStateException(
                        "Duplicate <" + TYPE_ELEMENT + "> for actorType: " + actorType);
            }
        }
        return caps;
    }

    /**
     * 校验类型 cap。加载期就挡住非法值，而不是等登记类型时才炸。
     *
     * @throws IllegalStateException cap 小于 1（含缺属性时的 0）时抛出
     */
    static void validateTypeCap(String actorType, int cap) {
        if (cap < 1) {
            throw new IllegalStateException(
                    "Invalid <" + TYPE_ELEMENT + "> cap for actorType " + actorType
                            + ", expected >= 1 but was " + cap
                            + " (cap 为 0 会让该类型所有消息永久阻塞)");
        }
    }

    /**
     * 读取默认生命周期策略，并对「不认识的名字」告警。不让它失败：配错不该让服务起不来，但必须留痕。
     * <p>
     * 名字不认识时会回退到 {@code ALWAYS_ALIVE}（永不回收），后果是内存随 actor 数单调增长，
     * 而<b>行为与日志都与「故意配成永久保活」完全一样</b> —— 这里把「回退发生了」打成 WARN。
     */
    private static ActorLifecyclePolicy readLifecyclePreset(Element element, ActorLane lane) {
        String configured = element.getAttribute(LIFECYCLE_ATTR);
        if (configured.isBlank()) {
            return SharedConfig.DEFAULT_LIFECYCLE;
        }
        String name = configured.trim();
        for (ActorLifecyclePreset preset : ActorLifecyclePreset.values()) {
            if (preset.name().equals(name)) {
                return preset;
            }
        }
        ActorLog.defaultLog.warn(
                "<ActorRuntimeConfig> unknown lifecycle, fallback applied: "
                        + "lane={}, configured={}, known={}, effective={}",
                lane,
                name,
                Arrays.toString(ActorLifecyclePreset.values()),
                SharedConfig.DEFAULT_LIFECYCLE.name()
        );
        return SharedConfig.DEFAULT_LIFECYCLE;
    }

    /**
     * 结构守卫：未知节点 / 未知属性 / 重复的单例节点一律失败。
     * <p>
     * {@code <Lane>} 与 {@code <Type>} 允许多次出现（重复由读取阶段按名字判重），
     * 其余节点每个只允许一份 —— {@code optionalChild} 取的是<b>第一个</b>匹配，
     * 写两份时第二份会被静默丢弃。
     *
     * @throws IllegalStateException 出现未知节点、未知属性或重复的单例节点
     */
    static void validateStructure(Element root) {
        checkAttributes(root);
        Map<String, Integer> singleCounts = new LinkedHashMap<>();
        NodeList children = root.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child.getNodeType() != Node.ELEMENT_NODE) {
                continue;
            }
            String nodeName = child.getNodeName();
            if (!ALLOWED_ATTRIBUTES.containsKey(nodeName)) {
                throw new IllegalStateException(
                        "Unknown node <" + nodeName + "> under <ActorRuntimeConfig>, known="
                                + ALLOWED_ATTRIBUTES.keySet()
                                + suggestion(ALLOWED_ATTRIBUTES.keySet(), nodeName));
            }
            checkAttributes((Element) child);
            if (LANE_ELEMENT.equals(nodeName) || TYPE_ELEMENT.equals(nodeName)) {
                continue;
            }
            int count = singleCounts.merge(nodeName, 1, Integer::sum);
            if (count > 1) {
                throw new IllegalStateException(
                        "Duplicate node <" + nodeName + ">: only the first one is read, the rest would be "
                                + "silently ignored (第 " + count + " 份不会生效)");
            }
        }
    }

    private static void checkAttributes(Element element) {
        Set<String> allowed = ALLOWED_ATTRIBUTES.get(element.getTagName());
        NamedNodeMap attributes = element.getAttributes();
        for (int i = 0; i < attributes.getLength(); i++) {
            String attributeName = attributes.item(i).getNodeName();
            // xmlns / xmlns:* 是文档元数据，不是配置项：解析器不读它，但有人加 schema 声明
            // 是很自然的事。把它判成「写错的键」会让一个与配置无关的改动卡住启动。
            if ("xmlns".equals(attributeName) || attributeName.startsWith("xmlns:")) {
                continue;
            }
            if (!allowed.contains(attributeName)) {
                throw new IllegalStateException(
                        "Unknown attribute " + attributeName + " on <" + element.getTagName() + ">, known="
                                + sortedNames(allowed)
                                + suggestion(allowed, attributeName)
                                + " (未知属性会被读成空串并静默回退默认值，等于没配)");
            }
        }
    }

    /**
     * 把名字排成固定顺序。
     * <p>
     * <b>为什么必须排</b>：白名单用的是 {@code Set.of(...)}，而它的迭代顺序
     * <b>每个 JVM 启动都不同</b>（不可变集合用了一个每进程随机的 salt）。直接用
     * {@code Set.toString()} 会让同一条配置错误在两次启动里打出两段不同的文本。
     */
    private static Set<String> sortedNames(Set<String> names) {
        return new TreeSet<>(names);
    }

    /**
     * 给未知的键名找一个最接近的合法名，附在报错里。
     * <p>
     * 两条判据，先包含、后距离：包含判据覆盖「少写了前缀」这一整类手误（编辑距离很大），
     * 距离判据的阈值随名字长度放宽。两条都不命中就返回空串 —— 宁可不说，也不要给误导性建议。
     * <p>
     * 遍历顺序必须是确定的：后缀匹配取「第一个」、距离匹配取「最小」，两者都可能平局，
     * 若直接遍历 {@code Set.of(...)} 会取决于每 JVM 随机的迭代顺序。这里先排序再挑。
     */
    private static String suggestion(Set<String> candidates, String actual) {
        String closest = closestName(candidates, actual);
        return closest == null ? "" : " (did you mean " + closest + "?)";
    }

    /**
     * 找「最接近的合法名字」，没有足够接近的就返回 {@code null}。判据与排序理由见 {@link #suggestion}。
     *
     * @param candidates 合法名字集合
     * @param actual     实际写的名字
     * @return 最接近的候选名，或 {@code null}
     */
    static String closestName(Set<String> candidates, String actual) {
        if (candidates.isEmpty() || actual == null || actual.isBlank()) {
            return null;
        }
        String actualLower = actual.toLowerCase(Locale.ROOT);
        if (actualLower.length() >= MIN_SUFFIX_SUGGESTION_LENGTH) {
            String suffixMatch = null;
            for (String candidate : sortedNames(candidates)) {
                if (candidate.toLowerCase(Locale.ROOT).endsWith(actualLower)
                        && (suffixMatch == null || isBetterSuggestion(candidate, suffixMatch))) {
                    suffixMatch = candidate;
                }
            }
            if (suffixMatch != null) {
                return suffixMatch;
            }
        }
        String best = null;
        int bestDistance = Integer.MAX_VALUE;
        for (String candidate : sortedNames(candidates)) {
            int distance = editDistance(actualLower, candidate.toLowerCase(Locale.ROOT));
            if (distance < bestDistance || (distance == bestDistance && isBetterSuggestion(candidate, best))) {
                bestDistance = distance;
                best = candidate;
            }
        }
        int threshold = Math.max(2, Math.min(4, best.length() / 3));
        return bestDistance <= threshold ? best : null;
    }

    /** 平局判据：更短的名字更可能才是用户想写的那个；同长取字典序。 */
    private static boolean isBetterSuggestion(String candidate, String current) {
        if (current == null) {
            return true;
        }
        if (candidate.length() != current.length()) {
            return candidate.length() < current.length();
        }
        return candidate.compareTo(current) < 0;
    }

    private static int editDistance(String left, String right) {
        int[] previous = new int[right.length() + 1];
        int[] current = new int[right.length() + 1];
        for (int j = 0; j <= right.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= left.length(); i++) {
            current[0] = i;
            for (int j = 1; j <= right.length(); j++) {
                int substitution = previous[j - 1] + (left.charAt(i - 1) == right.charAt(j - 1) ? 0 : 1);
                current[j] = Math.min(substitution, Math.min(previous[j] + 1, current[j - 1] + 1));
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return previous[right.length()];
    }

    /**
     * 取可选的子节点。找不到返回 null，由调用方回退内置默认值。
     * 重复出现仍由 {@code validateStructure} 拦住 —— 「可选」不等于「可以写两份」。
     */
    private static Element optionalChild(Element parent, String tagName) {
        NodeList nodeList = parent.getChildNodes();
        for (int i = 0; i < nodeList.getLength(); i++) {
            Node child = nodeList.item(i);
            if (child.getNodeType() == Node.ELEMENT_NODE && tagName.equals(child.getNodeName())) {
                return (Element) child;
            }
        }
        return null;
    }

    private static int getIntAttr(Element element, String attrName, int defaultValue) {
        String value = element.getAttribute(attrName);
        if (value.isBlank()) {
            return defaultValue;
        }
        return Integer.parseInt(value.trim());
    }

    /**
     * 校验窗口推导倍数。倍数 &lt; 1 会推导出 0 窗口，等于整个 runtime 停摆，因此直接失败。
     */
    static void validateWindowFactor(int windowFactor) {
        if (windowFactor < SharedConfig.MIN_WINDOW_FACTOR) {
            throw new IllegalStateException(
                    "Invalid windowFactor, expected >= " + SharedConfig.MIN_WINDOW_FACTOR
                            + " but was " + windowFactor
                            + " (倍数小于 1 会推导出 0 窗口，整个 runtime 停摆)");
        }
    }

    /**
     * 安全配置 XML 解析器：关掉外部实体，避免 XXE。
     * <p>
     * 注意：这里使用的 "http://..." 字符串是解析器功能键名，不是网络访问地址，
     * 调用 setFeature/setAttribute 不会主动对外发起 HTTP 请求。
     */
    private static void secureFactory(DocumentBuilderFactory factory) throws Exception {
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
    }
}
