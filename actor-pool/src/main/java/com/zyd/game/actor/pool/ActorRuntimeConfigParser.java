package com.zyd.game.actor.pool;

import com.zyd.game.actor.pool.ActorRuntimeConfig.RuntimeProfileConfig;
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
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static com.zyd.game.actor.pool.ActorRuntimeConfig.LIFECYCLE_ATTR;
import static com.zyd.game.actor.pool.ActorRuntimeConfig.MODULE_OVERRIDE_ELEMENT;
import static com.zyd.game.actor.pool.ActorRuntimeConfig.RECYCLE_TRIGGER_ATTR;

/**
 * {@code actor-pool/actor_runtime.xml} → {@link ActorRuntimeConfig} 的<b>解析器</b>（包内可见，不是对外 API）。
 * <p>
 * <b>为什么从 {@link ActorRuntimeConfig} 拆出来</b>：那个类此前同时承担两件事 ——
 * "把 XML 读成强类型配置（含默认值回退与加载期校验）"和"作为不可变的配置模型被查询"。
 * 前者是 ~380 行 DOM 代码，只在启动期跑一次；后者被运行期反复调用。
 * 拆分之后，{@code ActorRuntimeConfig} 只剩"模型 + 访问器"，读它的人不必翻过 DOM 细节。
 *
 * <h2>线程池版额外解析的两项</h2>
 * {@code Common.sharedWorkerPoolSize} / {@code Common.sharedWorkerQueueCapacity} 只在本模块存在
 * （虚拟线程版没有"平台线程池"这个概念），它们的校验也在本类 —— 见
 * {@link #validateSharedWorkerPoolSize(int)} 与 {@link #validateSharedWorkerQueueCapacity(int)}。
 *
 * <h2>与 {@link ActorRuntimeConfig} 的边界</h2>
 * <ul>
 *   <li>本类<b>只产出</b>配置对象，不持有任何状态、不缓存单例（单例在
 *       {@code ActorRuntimeConfig.SharedConfig} 里，仍由那边加载）；</li>
 *   <li>默认值与哨兵值仍放在 {@code SharedConfig}：它们同时被模型侧与解析侧使用，复制一份必然漂移；</li>
 *   <li>校验方法保持包内可见，并通过 {@link ActorRuntimeConfig} 的门面方法暴露给用例
 *       （{@code ActorRuntimeConfigTestAccess}），避免测试桥指向两个类。</li>
 * </ul>
 *
 * <h2>校验一律快速失败</h2>
 * 缺失关键节点、数值无法解析、语义非法（{@code windowFactor < 1}、{@code <Module>} 缺 name 或额度 &lt; 1、
 * 同名模块重复声明、池大小 / 队列容量 &lt; 1）、<b>写错的节点名或属性名</b>、<b>重复的必需节点</b>
 * 都直接抛异常：带着"以为配了其实没生效"的配置启动，排查成本远高于启动失败。
 * <b>唯一的两处例外</b>是 {@code lifecycle} / {@code recycleTrigger}
 * 写了不认识的枚举名 —— 那只会让回收不生效、不会让 runtime 停摆，所以回退到默认值并打 WARN
 * （回退必须可见）。
 * <p>
 * 为什么"写错的属性名"必须归到快速失败这一类（而不是像枚举名那样回退 + WARN）：
 * 枚举名写错至少还有一条 WARN 留下痕迹，而属性名写错<b>连 WARN 都没有</b> ——
 * {@code getAttribute} 对不存在的键返回空串，代码把它读成"没配"，行为与"故意不配"完全一致。
 * 详见 {@link #ALLOWED_ATTRIBUTES}。
 *
 * <h2>线程与调用时机</h2>
 * 只在类初始化（{@code ActorRuntimeConfig.SharedConfig}）或单测里调用；不持有锁、无可变静态状态。
 */
final class ActorRuntimeConfigParser {

    /**
     * 每个节点允许出现的属性名。<b>这张表是"配了没生效"的唯一防线</b>。
     * <p>
     * 为什么必须有它：DOM 的 {@code getAttribute("windowFactor")} 在属性不存在时返回<b>空串</b>，
     * 而 {@code getIntAttr} 把空串当"没配"回退默认值。于是 {@code windowFctor="384"} 这种笔误
     * 的结果是"配置里明明写着 384，引擎读到的却是默认值" —— 行为完全正常，日志里也没有任何痕迹。
     * 后果要到很久以后才炸，且炸在别处：窗口按默认倍数推导，1 核机器上
     * {@code moduleMaxConcurrentTasks=256 > 窗口}，启动报
     * {@code module permit exceeds runtime window} —— 报错里一个字都不会提到"你的属性名拼错了"。
     * <p>
     * 所以这里宁可失败：未知属性一律抛异常，并附上最接近的合法名。
     * <p>
     * 与读取点的一致性由用例守住（{@code ActorRuntimeConfigUnknownKeyTest} 冻结了这张表）：
     * 表里多登记一个名字，等于给一个没人读的键开了口子；少登记一个，合法配置会启动失败
     * （响亮失败，不是静默）。
     * <p>
     * 可见性为包内：本类本身就不导出，这只是为了让同包的用例能读到这张表做冻结断言，
     * 不构成任何对外 API。
     */
    static final Map<String, Set<String>> ALLOWED_ATTRIBUTES = allowedAttributes();

    /**
     * 启用"候选名以它结尾"这条包含判据的最短键名长度。
     * <p>
     * 取 8 的理由：{@code maxConcurrentTasks}（18）要能命中 {@code moduleMaxConcurrentTasks}，
     * 而 {@code name}（4）/ {@code size}（4）这类短碎片不该因为"恰好是某个长名的后缀"而乱提示。
     */
    private static final int MIN_SUFFIX_SUGGESTION_LENGTH = 8;

    /**
     * {@code <Global>} / {@code <Sworn>} 共用的档位属性。
     */
    private static Set<String> profileAttributes() {
        return Set.of(
                "maxConcurrentTasks",
                "windowFactor",
                "minWindowFactor",
                "maxMessagesPerSchedule",
                "mailboxCapacity",
                LIFECYCLE_ATTR,
                "mailboxRecyclerCheckMs",
                RECYCLE_TRIGGER_ATTR,
                "recycleCountTriggerThreshold",
                "recycleCountTriggerMinGrowth",
                "recycleCountTriggerCooldownMs",
                "recyclePressurePermitUsagePercent",
                "recyclePressureReadyQueueUsagePercent",
                "recyclePressureTriggerCooldownMs"
        );
    }

    private static Map<String, Set<String>> allowedAttributes() {
        Map<String, Set<String>> allowed = new LinkedHashMap<>();
        allowed.put("ActorRuntimeConfig", Set.of());
        allowed.put("Common", Set.of(
                "readyQueueCapacity",
                "moduleMaxConcurrentTasks",
                "windowFactor",
                "sharedWorkerPoolSize",
                "sharedWorkerQueueCapacity"));
        allowed.put("Global", profileAttributes());
        allowed.put("Sworn", profileAttributes());
        allowed.put(MODULE_OVERRIDE_ELEMENT, Set.of("name", "maxConcurrentTasks"));
        return allowed;
    }

    private ActorRuntimeConfigParser() {
    }

    /**
     * 解析一份配置 XML。
     * <p>
     * 单独暴露成方法（而不是把 DOM 代码塞在加载流程里）的唯一目的是<b>可测</b>：
     * 解析规则里有大量"必须失败"的语义校验（窗口倍数、模块额度、重复模块、池大小…），
     * 而单例只能加载 classpath 上那一份文件 —— 没有这个入口，这些规则就只剩"看代码"这一种验证方式。
     * <p>
     * 校验一律快速失败、不静默兜底：带着"以为配了其实没生效"的配置启动，
     * 排查成本远高于启动时报错。
     *
     * @param inputStream 配置 XML 流（本方法不关闭它，由调用方负责）
     * @throws Exception XML 解析失败或语义校验不通过时
     */
    static ActorRuntimeConfig parse(InputStream inputStream) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        secureFactory(factory);
        DocumentBuilder builder = factory.newDocumentBuilder();
        Document document = builder.parse(inputStream);
        Element root = document.getDocumentElement();
        if (root == null || !"ActorRuntimeConfig".equals(root.getTagName())) {
            throw new IllegalStateException("Invalid actor runtime config root, expected ActorRuntimeConfig");
        }

        // 先查"有没有写错的键"，再查"必需节点在不在"：若用户把 <Common> 拼成 <Commom>，
        // 前者给出的报错是「Unknown node <Commom>, did you mean Common?」，
        // 后者只会说「Missing node: Common」—— 后者会让人去翻"我明明写了 Common"。
        validateStructure(root);

        Element commonElement = requireChild(root, "Common");
        Element globalElement = requireChild(root, "Global");
        Element swornElement = requireChild(root, "Sworn");

        int readyQueueCapacity = getIntAttr(commonElement, "readyQueueCapacity", SharedConfig.DEFAULT_READY_QUEUE_CAPACITY);
        int moduleMaxConcurrentTasks = getIntAttr(commonElement, "moduleMaxConcurrentTasks", SharedConfig.DEFAULT_MODULE_MAX_CONCURRENT_TASKS);
        // 我让 windowFactor 非法时直接失败、不静默兜底：0 会让窗口退化为 0，等于整个 runtime 停摆。
        int windowFactor = getIntAttr(commonElement, "windowFactor", SharedConfig.DEFAULT_WINDOW_FACTOR);
        validateWindowFactor(windowFactor);
        // 我单独校验共享工作线程池：它的大小就是"全进程并行 mailbox 上限"，
        // 非法值直接失败 —— 0/负数会让所有 mailbox 无法执行，表现为整个服务静默停摆。
        int sharedWorkerPoolSize = getIntAttr(
                commonElement, "sharedWorkerPoolSize", SharedConfig.DEFAULT_SHARED_WORKER_POOL_SIZE);
        int sharedWorkerQueueCapacity = getIntAttr(
                commonElement, "sharedWorkerQueueCapacity", SharedConfig.DEFAULT_SHARED_WORKER_QUEUE_CAPACITY);
        validateSharedWorkerPoolSize(sharedWorkerPoolSize);
        validateSharedWorkerQueueCapacity(sharedWorkerQueueCapacity);

        RuntimeProfileConfig globalConfig = readProfileConfig(
                globalElement,
                SharedConfig.DEFAULT_GLOBAL_MAILBOX_CAPACITY
        );
        RuntimeProfileConfig swornConfig = readProfileConfig(
                swornElement,
                SharedConfig.DEFAULT_SWORN_MAILBOX_CAPACITY
        );
        Map<String, Integer> modulePermitOverrides = readModulePermitOverrides(root);
        if (!modulePermitOverrides.isEmpty()) {
            // 我要求启动时把分配表打出来：这是"按模块分配资源"唯一的可见证据 ——
            // 事后排查"某个模块为什么只跑到 X"时，第一件事就是确认它到底拿到了多少额度。
            ActorLog.defaultLog.info(
                    "<ActorRuntimeConfig> module permit overrides, default={}, overrides={}",
                    moduleMaxConcurrentTasks, modulePermitOverrides);
        }

        return new ActorRuntimeConfig(
                readyQueueCapacity,
                moduleMaxConcurrentTasks,
                modulePermitOverrides,
                windowFactor,
                sharedWorkerPoolSize,
                sharedWorkerQueueCapacity,
                globalConfig,
                swornConfig
        );
    }

    /**
     * 安全配置 XML 解析器。我关掉外部实体，避免 XXE。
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

    private static RuntimeProfileConfig readProfileConfig(
            Element profileElement,
            int defaultMailboxCapacity
    ) {
        // 我统一在加载期做默认值回退与格式约束，运行期不再出现"缺字段判空"分支。
        // 并发窗口默认值使用“自动推导”哨兵，由 ActorRuntimeFactory 按核数解析。
        int maxConcurrentTasks = getIntAttr(
                profileElement,
                "maxConcurrentTasks",
                SharedConfig.AUTO_MAX_CONCURRENT_TASKS
        );
        // 逐档位窗口推导覆盖：我用 0/不填表示继承 Common 与代码默认下界。
        // >0 时必须在加载期校验（倍数 < 1 会推导出 0 窗口，整个 runtime 停摆）。
        int profileWindowFactor = getIntAttr(profileElement, "windowFactor", SharedConfig.INHERIT_WINDOW_FACTOR);
        if (profileWindowFactor != SharedConfig.INHERIT_WINDOW_FACTOR) {
            validateWindowFactor(profileWindowFactor);
        }
        int profileMinWindowFactor = getIntAttr(profileElement, "minWindowFactor", SharedConfig.INHERIT_WINDOW_FACTOR);
        if (profileMinWindowFactor != SharedConfig.INHERIT_WINDOW_FACTOR) {
            validateMinWindowFactor(profileMinWindowFactor);
        }
        int maxMessagesPerSchedule = getIntAttr(profileElement, "maxMessagesPerSchedule", SharedConfig.DEFAULT_MAX_MESSAGES_PER_SCHEDULE);
        int mailboxCapacity = getIntAttr(profileElement, "mailboxCapacity", defaultMailboxCapacity);
        ActorLifecyclePolicy lifecycle = readLifecyclePreset(profileElement);
        long mailboxRecyclerCheckMs = getLongAttr(profileElement, "mailboxRecyclerCheckMs", SharedConfig.DEFAULT_MAILBOX_RECYCLER_CHECK_MS);
        ActorRecycleTriggerPreset recycleTriggerPreset = readRecycleTriggerPreset(profileElement);
        int recycleCountTriggerThreshold = getIntAttr(
                profileElement,
                "recycleCountTriggerThreshold",
                SharedConfig.DEFAULT_RECYCLE_COUNT_TRIGGER_THRESHOLD
        );
        int recycleCountTriggerMinGrowth = getIntAttr(
                profileElement,
                "recycleCountTriggerMinGrowth",
                SharedConfig.DEFAULT_RECYCLE_COUNT_TRIGGER_MIN_GROWTH
        );
        long recycleCountTriggerCooldownMs = getLongAttr(
                profileElement,
                "recycleCountTriggerCooldownMs",
                SharedConfig.DEFAULT_RECYCLE_COUNT_TRIGGER_COOLDOWN_MS
        );
        int recyclePressurePermitUsagePercent = getIntAttr(
                profileElement,
                "recyclePressurePermitUsagePercent",
                SharedConfig.DEFAULT_RECYCLE_PRESSURE_PERMIT_USAGE_PERCENT
        );
        int recyclePressureReadyQueueUsagePercent = getIntAttr(
                profileElement,
                "recyclePressureReadyQueueUsagePercent",
                SharedConfig.DEFAULT_RECYCLE_PRESSURE_READY_QUEUE_USAGE_PERCENT
        );
        long recyclePressureTriggerCooldownMs = getLongAttr(
                profileElement,
                "recyclePressureTriggerCooldownMs",
                SharedConfig.DEFAULT_RECYCLE_PRESSURE_TRIGGER_COOLDOWN_MS
        );
        return new RuntimeProfileConfig(
                maxConcurrentTasks,
                profileWindowFactor,
                profileMinWindowFactor,
                maxMessagesPerSchedule,
                mailboxCapacity,
                lifecycle,
                mailboxRecyclerCheckMs,
                recycleTriggerPreset,
                recycleCountTriggerThreshold,
                recycleCountTriggerMinGrowth,
                recycleCountTriggerCooldownMs,
                recyclePressurePermitUsagePercent,
                recyclePressureReadyQueueUsagePercent,
                recyclePressureTriggerCooldownMs
        );
    }

    /**
     * 读取默认生命周期策略，并对"不认识的名字"告警。我不让它失败：配错不该让服务起不来，但必须留痕。
     * <p>
     * 取值是 {@link ActorLifecyclePreset} 的枚举名（例如 {@code ALWAYS_ALIVE} / {@code IDLE_30_MIN}）。
     * <p>
     * <b>为什么必须在这里告警</b>：名字不认识时会回退到 {@code ALWAYS_ALIVE}（永不回收）。
     * 后果是内存随 actor 数单调增长（实测约 1KB/actor），而<b>行为与日志都与
     * "故意配成永久保活"完全一样</b> —— 事后没人能从现场区分这两种情况。
     * 这里把"回退发生了"打成 WARN，带上原始名字、合法清单与最终生效值。
     * <p>
     * 为什么<b>不</b>抛异常（同文件里 {@link #validateWindowFactor(int)} 就是抛的）：
     * 名字写错不会让 runtime 停摆，只会让回收不生效；把它升级成"服务起不来"
     * 会让一个配置笔误变成一次可用性事故。回退保留，但必须可见。
     */
    private static ActorLifecyclePolicy readLifecyclePreset(Element profileElement) {
        String configured = profileElement.getAttribute(LIFECYCLE_ATTR);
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
                        + "profile={}, configured={}, known={}, effective={}",
                profileElement.getTagName(),
                name,
                Arrays.toString(ActorLifecyclePreset.values()),
                SharedConfig.DEFAULT_LIFECYCLE.name()
        );
        return SharedConfig.DEFAULT_LIFECYCLE;
    }

    /**
     * 读取回收触发预设，并对"不认识的名字"告警。我同样不让它失败，理由与
     * {@link #readLifecyclePreset(Element)} 相同：回退必须可见）。
     */
    private static ActorRecycleTriggerPreset readRecycleTriggerPreset(Element profileElement) {
        String configured = profileElement.getAttribute(RECYCLE_TRIGGER_ATTR);
        if (configured.isBlank()) {
            return SharedConfig.DEFAULT_RECYCLE_TRIGGER_PRESET;
        }
        String name = configured.trim();
        for (ActorRecycleTriggerPreset preset : ActorRecycleTriggerPreset.values()) {
            if (preset.name().equals(name)) {
                return preset;
            }
        }
        ActorLog.defaultLog.warn(
                "<ActorRuntimeConfig> unknown recycleTrigger, fallback applied: "
                        + "profile={}, configured={}, known={}, effective={}",
                profileElement.getTagName(),
                name,
                Arrays.toString(ActorRecycleTriggerPreset.values()),
                SharedConfig.DEFAULT_RECYCLE_TRIGGER_PRESET.name()
        );
        return SharedConfig.DEFAULT_RECYCLE_TRIGGER_PRESET;
    }

    /**
     * 读取可选的按模块额度覆盖。我要求 {@code <Module name="..." maxConcurrentTasks="..."/>} 这种形状。
     * <p>
     * 三条都直接失败而不兜底，理由与其它配置一致 —— 带着"以为配了其实没生效"的额度启动，
     * 排查成本远高于启动失败：
     * <ul>
     *   <li>缺 {@code name} 或名字为空白：无法与任何模块对应，静默忽略等于没配；</li>
     *   <li>额度 &lt; 1：额度 0 会让该模块所有消息永久阻塞（见 {@code ActorManager#modulePermit}）；</li>
     *   <li>同名模块重复声明：后者覆盖前者会让"配置文件里明明写了两个值"变成谜题。</li>
     * </ul>
     *
     * @return 模块名 → 额度；没有 {@code <Module>} 元素时返回空表
     */
    private static Map<String, Integer> readModulePermitOverrides(Element root) {
        Map<String, Integer> overrides = new LinkedHashMap<>();
        NodeList children = root.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child.getNodeType() != Node.ELEMENT_NODE
                    || !MODULE_OVERRIDE_ELEMENT.equals(child.getNodeName())) {
                continue;
            }
            Element element = (Element) child;
            String module = element.getAttribute("name").trim();
            if (module.isEmpty()) {
                throw new IllegalStateException(
                        "Invalid <" + MODULE_OVERRIDE_ELEMENT + "> without name attribute");
            }
            int permit = getIntAttr(element, "maxConcurrentTasks", 0);
            validateModuleOverridePermit(module, permit);
            if (overrides.putIfAbsent(module, permit) != null) {
                throw new IllegalStateException(
                        "Duplicate <" + MODULE_OVERRIDE_ELEMENT + "> for module: " + module);
            }
        }
        return overrides;
    }

    /**
     * 校验按模块覆盖的额度。我在加载期就挡住非法值，而不是等登记模块时才炸。
     *
     * @throws IllegalStateException 额度小于 1（含缺属性时的 0）时抛出
     */
    static void validateModuleOverridePermit(String module, int permit) {
        if (permit < 1) {
            throw new IllegalStateException(
                    "Invalid <" + MODULE_OVERRIDE_ELEMENT + "> maxConcurrentTasks for module " + module
                            + ", expected >= 1 but was " + permit
                            + " (额度为 0 会让该模块所有消息永久阻塞)");
        }
    }

    /**
     * 结构守卫：未知节点 / 未知属性 / 重复的必需节点一律失败。
     * <p>
     * <b>为什么重复节点也要失败</b>：{@link #requireChild(Element, String)} 取的是<b>第一个</b>匹配，
     * 所以写两份 {@code <Global>} 时第二份被静默丢弃 —— 与"配了没生效"是同一类事故，
     * 而且更难发现（两份都在文件里，改的是被丢弃的那份）。
     * <p>
     * 只做字符串比较与一次子节点遍历，跑在启动期（{@code SharedConfig} 类初始化时一次），
     * 不在任何消息路径上。
     *
     * @throws IllegalStateException 出现未知节点、未知属性或重复的 {@code Common}/{@code Global}/{@code Sworn}
     */
    static void validateStructure(Element root) {
        checkAttributes(root);
        Map<String, Integer> requiredCounts = new LinkedHashMap<>();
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
            if (MODULE_OVERRIDE_ELEMENT.equals(nodeName)) {
                continue;
            }
            int count = requiredCounts.merge(nodeName, 1, Integer::sum);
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
            // 是很自然的事。把它判成"写错的键"会让一个与配置无关的改动卡住启动。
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
     * {@code Set.toString()} 会让同一条配置错误在两次启动里打出两段不同的文本 ——
     * 对着日志 diff 的人会以为配置变了，而实际上只是集合顺序变了。
     * 排序只在报错路径上发生，不影响任何正常路径。
     */
    private static Set<String> sortedNames(Set<String> names) {
        return new TreeSet<>(names);
    }

    /**
     * 给未知的键名找一个最接近的合法名，附在报错里。
     * <p>
     * 两条判据，先包含、后距离：
     * <ol>
     *   <li><b>包含</b>：候选名以它结尾（{@code maxConcurrentTasks} → {@code moduleMaxConcurrentTasks}）。
     *       这是"少写了前缀"这一整类手误，编辑距离是 6（差一个 {@code module}），按距离判不出来，
     *       而这恰恰是最容易犯的错 —— {@code <Global>} 上叫 {@code maxConcurrentTasks}、
     *       {@code <Common>} 上叫 {@code moduleMaxConcurrentTasks}。
     *       只对长度 &ge; 8 的键名启用，避免短碎片（{@code name}、{@code size}）乱命中。</li>
     *   <li><b>距离</b>：阈值随名字长度放宽，短名字差 1 个字符就可能完全是另一个键
     *       （{@code name} / {@code size}），长名字差 3 个才更像笔误
     *       （{@code recycleCountTriggerMinGrowth}）。</li>
     * </ol>
     * 两条都不命中就返回空串 —— 宁可不说，也不要给一个误导性的"did you mean"。
     * <p>
     * <b>遍历顺序必须是确定的</b>：后缀匹配取"第一个"，距离匹配取"最小"，两者都可能平局
     * （例如未知名同时是 {@code fooBar} 与 {@code bazFooBar} 的后缀）。若直接遍历
     * {@code Set.of(...)}，平局时选谁取决于每 JVM 随机的迭代顺序 ——
     * 于是同一条错误在两次启动里可能建议不同的名字，用例也会偶发失败。
     * 这里先排序，再按"更短优先、其次字典序"挑，结果与运行次数无关。
     */
    private static String suggestion(Set<String> candidates, String actual) {
        String closest = closestName(candidates, actual);
        return closest == null ? "" : " (did you mean " + closest + "?)";
    }

    /**
     * 找"最接近的合法名字"，没有足够接近的就返回 {@code null}。判据与排序理由见 {@link #suggestion}。
     * <p>
     * <b>为什么抽出来</b>：同一个判据有两个调用方、两个方向 ——
     * <ul>
     *   <li>属性名 / 节点名写错 → 报错里附"did you mean"（{@link #suggestion}）；</li>
     *   <li>已登记的模块名与配置里 {@code <Module name>} 只差一点 → {@code ModuleActorEntry} 打 WARN。
     *       那条路径不在本类里（它需要"某个模块正在登记"这个上下文），本方法只是判据。</li>
     * </ul>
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

    /** 平局判据：更短的名字更可能才是用户想写的那个（{@code fooBar} 优先于 {@code bazFooBar}）；同长取字典序。 */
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

    private static Element requireChild(Element parent, String tagName) {
        NodeList nodeList = parent.getChildNodes();
        for (int i = 0; i < nodeList.getLength(); i++) {
            Node child = nodeList.item(i);
            if (child.getNodeType() == Node.ELEMENT_NODE && tagName.equals(child.getNodeName())) {
                return (Element) child;
            }
        }
        // 我让缺失关键节点直接失败，避免带着不完整配置启动。
        throw new IllegalStateException("Missing node: " + tagName);
    }

    private static int getIntAttr(Element element, String attrName, int defaultValue) {
        String value = element.getAttribute(attrName);
        if (value.isBlank()) {
            return defaultValue;
        }
        return Integer.parseInt(value.trim());
    }

    private static long getLongAttr(Element element, String attrName, long defaultValue) {
        String value = element.getAttribute(attrName);
        if (value.isBlank()) {
            return defaultValue;
        }
        return Long.parseLong(value.trim());
    }

    /**
     * 校验并发窗口推导倍数。我在这里挡住 &lt; 1：那会让窗口退化成 0。
     * <p>
     * 倍数小于 1 会让推导出的窗口为 0，整个 runtime 无法调度任何消息，属于非法配置：
     * 这里直接抛异常快速失败，不做静默兜底。
     *
     * @throws IllegalStateException 倍数小于 {@code MIN_WINDOW_FACTOR} 时抛出。
     */
    static void validateWindowFactor(int windowFactor) {
        if (windowFactor < SharedConfig.MIN_WINDOW_FACTOR) {
            throw new IllegalStateException(
                    "Invalid windowFactor, expected >= " + SharedConfig.MIN_WINDOW_FACTOR
                            + " but was " + windowFactor);
        }
    }

    /**
     * 校验逐档位的自动推导下界覆盖。我同样要求 &gt;= 1，理由同上。
     * <p>
     * 与倍数同理：小于 1 的下界没有任何意义（它只会让"核数 × 下界"退化），属于非法配置。
     * 注意 0 是"继承"哨兵，不在这里校验（调用方已先判过）。
     *
     * @throws IllegalStateException 下界小于 {@code MIN_WINDOW_FACTOR} 时抛出。
     */
    static void validateMinWindowFactor(int minWindowFactor) {
        if (minWindowFactor < SharedConfig.MIN_WINDOW_FACTOR) {
            throw new IllegalStateException(
                    "Invalid minWindowFactor, expected >= " + SharedConfig.MIN_WINDOW_FACTOR
                            + " but was " + minWindowFactor
                            + " (0 means inherit, do not write 0 explicitly for validation)");
        }
    }

    /**
     * 校验共享工作线程池大小（线程池版独有）。我在这里挡住 &lt; 1：池里没线程等于整个服务静默停摆。
     * <p>
     * 小于 1 时池里没有任何线程，所有 mailbox 都无法执行 —— 表现为整个服务静默停摆
     * （提交照样成功、消息照样入队，只是永远不跑），所以这里直接快速失败。
     *
     * @throws IllegalStateException 池大小小于 {@code MIN_SHARED_WORKER_POOL_SIZE} 时抛出。
     */
    static void validateSharedWorkerPoolSize(int sharedWorkerPoolSize) {
        if (sharedWorkerPoolSize < SharedConfig.MIN_SHARED_WORKER_POOL_SIZE) {
            throw new IllegalStateException(
                    "Invalid sharedWorkerPoolSize, expected >= " + SharedConfig.MIN_SHARED_WORKER_POOL_SIZE
                            + " but was " + sharedWorkerPoolSize);
        }
    }

    /**
     * 校验共享工作线程池队列容量（线程池版独有）。我挡住 0：那会退化成 SynchronousQueue 语义。
     * <p>
     * 容量 0 会让有界队列退化成 {@code SynchronousQueue} 语义：池满即立刻触发
     * {@code CallerRunsPolicy}，把业务塞回 dispatcher 线程执行。这通常不是使用者想要的
     * （dispatcher 被拉去跑业务 = 停止调度其它 actor），因此直接快速失败而不是静默接受。
     *
     * @throws IllegalStateException 队列容量小于 1 时抛出。
     */
    static void validateSharedWorkerQueueCapacity(int sharedWorkerQueueCapacity) {
        if (sharedWorkerQueueCapacity < 1) {
            throw new IllegalStateException(
                    "Invalid sharedWorkerQueueCapacity, expected >= 1 but was " + sharedWorkerQueueCapacity);
        }
    }
}
