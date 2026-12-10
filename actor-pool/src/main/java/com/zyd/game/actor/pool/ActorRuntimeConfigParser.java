package com.zyd.game.actor.pool;

import com.zyd.game.actor.pool.ActorRuntimeConfig.LaneConfig;
import com.zyd.game.actor.pool.ActorRuntimeConfig.SharedConfig;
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

import static com.zyd.game.actor.pool.ActorRuntimeConfig.LANE_ELEMENT;
import static com.zyd.game.actor.pool.ActorRuntimeConfig.LIFECYCLE_ATTR;
import static com.zyd.game.actor.pool.ActorRuntimeConfig.TYPE_ELEMENT;

/**
 * {@code actor-pool/actor_runtime.xml} → {@link ActorRuntimeConfig} 的解析器（包内可见）。
 * <p>
 * 校验一律快速失败：缺失关键节点、数值非法、lane 名未知、{@code window} 与 {@code windowFactor}
 * 二选一被破坏、重复声明、写错的节点名或属性名，都直接抛异常。
 * <p>
 * <b>线程池版额外解析</b>：{@code Common.sharedWorkerPoolSize} / {@code Common.sharedWorkerQueueCapacity}。
 * 池大小 &lt; 1 会让所有 mailbox 无法执行（整个服务静默停摆），队列容量 0 会退化成
 * {@code SynchronousQueue} 语义，两者都在加载期失败。
 */
final class ActorRuntimeConfigParser {

    /**
     * 每个节点允许出现的属性名。这张表是「配了没生效」的唯一防线。
     */
    static final Map<String, Set<String>> ALLOWED_ATTRIBUTES = allowedAttributes();

    /**
     * 启用「候选名以它结尾」这条包含判据的最短键名长度。
     */
    private static final int MIN_SUFFIX_SUGGESTION_LENGTH = 8;

    /**
     * {@code <Lane>} 允许的属性。{@code lane} 刻意不在任何白名单里：lane 只能由代码声明。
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
        allowed.put("Common", Set.of(
                "readyQueueCapacity",
                "sharedWorkerPoolSize",
                "sharedWorkerQueueCapacity"));
        allowed.put(LANE_ELEMENT, laneAttributes());
        allowed.put(TYPE_ELEMENT, Set.of("name", "cap"));
        return allowed;
    }

    private ActorRuntimeConfigParser() {
    }

    /**
     * 解析一份配置 XML。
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

        validateStructure(root);

        Element commonElement = optionalChild(root, "Common");
        int readyQueueCapacity = commonElement == null
                ? SharedConfig.DEFAULT_READY_QUEUE_CAPACITY
                : getIntAttr(commonElement, "readyQueueCapacity", SharedConfig.DEFAULT_READY_QUEUE_CAPACITY);
        int sharedWorkerPoolSize = commonElement == null
                ? SharedConfig.DEFAULT_SHARED_WORKER_POOL_SIZE
                : getIntAttr(commonElement, "sharedWorkerPoolSize", SharedConfig.DEFAULT_SHARED_WORKER_POOL_SIZE);
        int sharedWorkerQueueCapacity = commonElement == null
                ? SharedConfig.DEFAULT_SHARED_WORKER_QUEUE_CAPACITY
                : getIntAttr(commonElement, "sharedWorkerQueueCapacity", SharedConfig.DEFAULT_SHARED_WORKER_QUEUE_CAPACITY);
        validateSharedWorkerPoolSize(sharedWorkerPoolSize);
        validateSharedWorkerQueueCapacity(sharedWorkerQueueCapacity);

        Map<ActorLane, LaneConfig> lanes = readLanes(root, registry);
        Map<String, Integer> typeCaps = readTypeCaps(root);

        return new ActorRuntimeConfig(
                readyQueueCapacity,
                sharedWorkerPoolSize,
                sharedWorkerQueueCapacity,
                lanes,
                typeCaps);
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
     * 校验 lane 名。未知名字直接失败并给出候选名。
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
     * 读取可选的 {@code <Type name cap>}。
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
     * 校验类型 cap。cap 为 0 会让该类型所有消息永久阻塞，加载期直接失败。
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
     * 读取默认生命周期策略，对不认识的枚举名回退 + WARN（不让服务起不来，但必须留痕）。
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

    private static Set<String> sortedNames(Set<String> names) {
        return new TreeSet<>(names);
    }

    /**
     * 给未知的键名找一个最接近的合法名，附在报错里。
     */
    private static String suggestion(Set<String> candidates, String actual) {
        String closest = closestName(candidates, actual);
        return closest == null ? "" : " (did you mean " + closest + "?)";
    }

    /**
     * 找「最接近的合法名字」，没有足够接近的就返回 {@code null}。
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
     * 校验窗口推导倍数。倍数 &lt; 1 会推导出 0 窗口，整个 runtime 停摆。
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
     * 校验共享工作线程池大小（线程池版独有）。小于 1 时池里没有任何线程，
     * 所有 mailbox 都无法执行 —— 表现为整个服务静默停摆，所以直接快速失败。
     */
    static void validateSharedWorkerPoolSize(int sharedWorkerPoolSize) {
        if (sharedWorkerPoolSize < SharedConfig.MIN_SHARED_WORKER_POOL_SIZE) {
            throw new IllegalStateException(
                    "Invalid sharedWorkerPoolSize, expected >= " + SharedConfig.MIN_SHARED_WORKER_POOL_SIZE
                            + " but was " + sharedWorkerPoolSize);
        }
    }

    /**
     * 校验共享工作线程池队列容量（线程池版独有）。容量 0 会让有界队列退化成
     * {@code SynchronousQueue} 语义：池满即立刻触发 CallerRunsPolicy，把业务塞回 dispatcher 线程执行。
     */
    static void validateSharedWorkerQueueCapacity(int sharedWorkerQueueCapacity) {
        if (sharedWorkerQueueCapacity < 1) {
            throw new IllegalStateException(
                    "Invalid sharedWorkerQueueCapacity, expected >= 1 but was " + sharedWorkerQueueCapacity);
        }
    }

    /**
     * 安全配置 XML 解析器：关掉外部实体，避免 XXE。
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
