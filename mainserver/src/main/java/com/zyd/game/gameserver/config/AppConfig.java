package com.zyd.game.gameserver.config;

import com.zyd.game.gameserver.log.MainLogger;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.SAXException;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;

/**
 * 应用侧的 XML 配置读取（{@code <KeyValueBatch>} 里的键值），<b>不依赖任何引擎</b>。
 *
 * <p><b>为什么不能读引擎</b>：基础设施第一段（资源库）跑在引擎起来<b>之前</b>，
 * 那时任何引擎侧配置门面都还没装配 —— 现象是 NPE，而它会被读成「引擎起不来」，排查方向全错。
 * 所以配置读取必须在应用侧自成一套（只依赖 JDK 的 XML 解析）。
 *
 * <p><b>语义与外部侧逐条对齐</b>（外部侧实现经 {@code javap} 反编译核对：
 * {@code MSConfig} → {@code KeyValueBatchConfig} → {@code XmlHelper.mergeXmlRoot}；
 * {@code isTextOnly} / {@code getTextTrim} 的源码从 dom4j 2.1.4 sources jar 读过）：
 * <ul>
 *   <li>读两个文件：{@code msConfig.xml} 与 {@code msWorkspaceConfig.xml}，目录分别来自系统属性
 *       {@code MSSystemPropertyKeys.CONFIG_PATH} 与 {@code WORKSPACE_CONFIG_PATH}，
 *       <b>默认 {@code classpath:mainserver-config/}</b>（2026-12-03 起；此前是 {@code ./config/}）。
 *       默认值指向模块自己的 {@code src/main/resources/mainserver-config/}，所以 IDE 里零参数就能起；
 *       部署方仍然用 {@code -D...configPath=<目录>} 覆盖，显式属性优先。
 *       属性名沿用既有部署，部署脚本不用改；</li>
 *   <li>两个文件里的 {@code <KeyValueBatch>} <b>都</b>收集，顺序是 {@code msConfig.xml} 在前
 *       （外部侧把 workspace 的子元素追加到 msConfig 的子元素之后）；</li>
 *   <li>收哪些子元素：外部侧判据是 dom4j 的 {@code Element.isTextOnly()} —— 它对<b>空元素</b>
 *       返回 {@code true}、对<b>注释</b>也返回 {@code true}（{@code Comment} 实现 {@code CharacterData}）、
 *       对 <b>CDATA</b> 同样返回 {@code true}；只有<b>子元素</b>、{@code ProcessingInstruction}、
 *       实体引用会返回 {@code false}。本类按同一判据实现；</li>
 *   <li>值怎么取：外部侧是 {@code Element.getTextTrim()} —— 它<b>不是</b>单纯的 {@code trim()}：
 *       先把 TEXT / CDATA / 实体引用的文本拼接（注释贡献空串），再用 {@code StringTokenizer}
 *       把<b>内部</b>连续空白压成一个空格并去掉首尾。所以 {@code <A>a   b</A>} 读出来是
 *       {@code a b}。本类按同一规则归一化；</li>
 *   <li><b>同键以先出现的为准</b>，重复只记 warn 不覆盖（外部侧同样如此）。</li>
 * </ul>
 *
 * <p><b>为什么这些边界要写清、要有用例</b>：只在当前生产 XML 上取值相同，证明不了「所有旧语义相同」——
 * 生产配置里恰好没有空元素、CDATA、带注释的键。一旦部署方在配置里写了一个空元素，旧引擎读到的是
 * 空串、本类读到的是「缺键」，两者的分支完全不同（例如 {@code Boolean.parseBoolean(null)} 与
 * {@code parseBoolean("")} 恰好都是 false，但 {@code Integer.parseInt(null)} 与
 * {@code parseInt("")} 是两个不同的异常）。这类差异不会在启动期报错，只会在某个业务分支上表现出来。
 * 边界用例见 {@code AppConfigTest} 与 {@code AppConfigEdgeCaseEquivalenceTest}（后者用外部侧
 * {@code MSConfig} 当判据逐键比对）。
 *
 * <p><b>并发</b>：{@link #values} 是 {@code volatile} 指向的<b>不可变</b>快照，读路径无锁。
 * 首次读取时的竞态最多让两个线程各装载一次，两次结果相同且对象不可变，因此没有副作用
 * （本模块禁用 {@code synchronized}，这里也不需要）。{@link #reload()} 只允许在<b>启动期、没有并发读</b>时调用
 * —— 测试样例换配置目录、或测试换配置时用。它<b>整体替换</b>快照，所以读者要么看到旧快照、要么看到新快照，
 * 不会看到两份文件混在一起；装载失败时旧快照保持不动。
 *
 * <p><b>边界</b>：只解析 {@code <KeyValueBatch>}；{@code <ServerObserver>} / {@code <ProtocolConfig>} /
 * {@code <ExtensionFactory>} 这些<b>结构段</b>仍由引擎自己解析，本类不碰。
 * 文件不存在或解析失败一律<b>启动期抛异常并指名文件与系统属性</b>，不降级成空配置
 * —— 空配置的表现是「服务起来了、登录全失败」，比启动失败难查得多。
 */
public final class AppConfig {

    /**
     * 系统属性名：{@code msConfig.xml} 所在目录。
     *
     * <p><b>改名必须四处同时改</b>（2026-12-03 从旧前缀改成现在这个）：本类、
     * {@code src/main/dist/mainserver.bat} / {@code mainserver.sh}、
     * {@code ops-toolkit} 的 {@code OwnEngineBootstrapProbe}、以及
     * {@code docs/own-engine-deployment.md} 的启动参数表。漏一处的现象是「升级后找不到配置」，
     * 而报错只会说「文件不存在」—— 所以改之前先全局搜这个字符串。
     *
     * <p><b>为什么公开</b>：部署方要按这个名字设 {@code -D}，探针/测试辅助要按它切目录。原先它是包内可见，
     * 于是探针里各写了一遍字符串字面量 —— 那两处一旦与这里漂移，现象是「探针读的还是旧目录」。
     */
    public static final String CONFIG_PATH_PROPERTY = "com.zyd.game.mainserver.configPath";

    /** 系统属性名：{@code msWorkspaceConfig.xml} 所在目录。四处同时改的约束同上。 */
    public static final String WORKSPACE_CONFIG_PATH_PROPERTY = "com.zyd.game.mainserver.workspaceConfigPath";

    /** 类路径前缀（与引擎 {@code YamlHelper.CLASSPATH_PREFIX} 同一写法）。 */
    public static final String CLASSPATH_PREFIX = "classpath:";

    /**
     * 默认目录：模块自己的 {@code src/main/resources/mainserver-config/}。
     *
     * <p><b>为什么默认值改成类路径（2026-12-03）</b>：配置要「固定在项目里」，IDE 里零参数启动
     * 不该依赖工作目录下恰好有一份 {@code config/}。显式 {@code -D} 仍然优先 —— 部署方指向
     * 外部目录时行为不变，classpath 只是「没配时的默认值」。
     *
     * <p>相对路径的 {@code ./config/} 不再作为默认：它会让「在哪运行」决定读哪份配置，
     * 而 IDE 与发行包的工作目录不同，症状是「改了配置没生效」。
     */
    static final String DEFAULT_CONFIG_PATH = "classpath:mainserver-config/";

    /** 主配置文件名。公开是为了让探针/测试辅助复制配置时不各写一份字符串。 */
    public static final String CONFIG_FILE_NAME = "msConfig.xml";

    /** 工作区配置文件名。 */
    public static final String WORKSPACE_CONFIG_FILE_NAME = "msWorkspaceConfig.xml";

    private static final String KEY_VALUE_BATCH = "KeyValueBatch";

    /** 当前快照；{@code null} 表示尚未装载（下次读取时装）。 */
    private static volatile Map<String, String> values;

    private AppConfig() {
    }

    /**
     * 取一个配置值；键不存在返回 {@code null}（与外部侧 {@code getValueByKey} 一致，不做默认值兜底）。
     * 返回值已按外部侧 {@code getTextTrim()} 归一化：首尾空白去掉、内部连续空白压成一个空格。
     */
    public static String get(String key) {
        return snapshot().get(key);
    }

    /**
     * 取整数配置；键不存在返回 {@code defaultValue}。
     *
     * <p>与外部侧 {@code getIntValueByKey} 一致：键存在但值不是整数时<b>抛</b>
     * {@code NumberFormatException}（不静默退回默认值 —— 那样配错了也能跑起来）。
     */
    public static int getInt(String key, int defaultValue) {
        String value = snapshot().get(key);
        return value == null ? defaultValue : Integer.parseInt(value);
    }

    /** 取长整数配置；键不存在返回 {@code defaultValue}，值非法时抛 {@code NumberFormatException}。 */
    public static long getLong(String key, long defaultValue) {
        String value = snapshot().get(key);
        return value == null ? defaultValue : Long.parseLong(value);
    }

    /**
     * 取布尔配置；键不存在返回 {@code defaultValue}。
     *
     * <p>与外部侧 {@code getBooleanValueByKey} 一致：键存在就 {@code Boolean.parseBoolean(value)}，
     * 因此<b>空串是 {@code false}</b>，而不是「退回默认值」。这条以前写成了「空白值返回默认值」，
     * 与外部侧不一致；改回来是因为空元素在外部侧是<b>存在的键</b>（值为空串），
     * 若这里退回默认值，同一个 {@code <EnableBackdoor></EnableBackdoor>} 在两套引擎下会得到不同的开关。
     */
    public static boolean getBoolean(String key, boolean defaultValue) {
        String value = snapshot().get(key);
        return value == null ? defaultValue : Boolean.parseBoolean(value);
    }

    /**
     * 重新装载（丢弃旧快照）。
     *
     * <p><b>为什么需要它</b>：快照是进程级的，而探针/测试辅助会在同一个 JVM 里换配置目录
     * （例如 {@code OwnEngineWorkDir} 每准备一次就换一次）。不重装的话第二次读到的是上一次的值，
     * 现象是「配置改了没生效」而构建全绿。调用时机：<b>系统属性改完之后、启动引擎之前</b>。
     *
     * <p>失败时抛异常，且旧快照<b>保持不动</b>（不会因为一次失败的装载把可用配置弄没）。
     */
    public static void reload() {
        values = load();
    }

    /**
     * 丢弃快照：下一次读取时按<b>当时</b>的系统属性重新装载。
     *
     * <p><b>为什么公开</b>：它只给测试样例与用例用（改完系统属性后清全局状态，避免「上一个测试样例的值漏到
     * 下一个」）。生产路径不该调它 —— 换配置目录在生产里意味着重启，而重启不需要清快照。
     * 放在这里而不是复制一份测试专用开关，是为了让「快照是进程级的」这件事只有一个说法。
     */
    public static void reset() {
        values = null;
    }

    private static Map<String, String> snapshot() {
        Map<String, String> current = values;
        if (current == null) {
            current = load();
            values = current;
        }
        return current;
    }

    private static Map<String, String> load() {
        Element configRoot = loadRoot(CONFIG_FILE_NAME, CONFIG_PATH_PROPERTY);
        Element workspaceRoot = loadRoot(WORKSPACE_CONFIG_FILE_NAME, WORKSPACE_CONFIG_PATH_PROPERTY);
        Map<String, String> loaded = new HashMap<String, String>();
        // 顺序即优先级：msConfig.xml 在前，与外部侧 mergeXmlRoot(workspace, config) 的结果一致。
        collectKeyValues(configRoot, loaded);
        collectKeyValues(workspaceRoot, loaded);
        return Map.copyOf(loaded);
    }

    private static Element loadRoot(String fileName, String propertyName) {
        String dir = System.getProperty(propertyName, DEFAULT_CONFIG_PATH);
        if (dir != null && dir.startsWith(CLASSPATH_PREFIX)) {
            return loadClasspathRoot(fileName, propertyName, dir);
        }
        Path file = Paths.get(dir, fileName);
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("配置缺失：找不到 " + file.toAbsolutePath()
                    + "（目录来自系统属性 -D" + propertyName + "=" + dir + "，缺省 " + DEFAULT_CONFIG_PATH + "）");
        }
        try (InputStream in = Files.newInputStream(file)) {
            return parseRoot(in, file.toAbsolutePath().toString());
        } catch (IOException e) {
            throw new IllegalStateException("配置读取失败：" + file.toAbsolutePath(), e);
        }
    }

    /**
     * 从 classpath 读一个 XML 配置根元素。
     *
     * <p><b>为什么先取上下文 classloader</b>：配置在应用自己的 jar 里，而线程上下文 classloader
     * 才是容器/代理环境下「应用类」的那一个；退回本类 classloader 只覆盖「配置与本类同一个 jar」
     * 的情形（本模块正是如此，但引擎/工具被别处复用时不一定）。
     */
    private static Element loadClasspathRoot(String fileName, String propertyName, String dir) {
        String base = dir.substring(CLASSPATH_PREFIX.length());
        if (base.startsWith("/")) {
            base = base.substring(1);
        }
        if (!base.isEmpty() && !base.endsWith("/")) {
            base += "/";
        }
        String resource = base + fileName;
        ClassLoader contextLoader = Thread.currentThread().getContextClassLoader();
        InputStream in = contextLoader == null ? null : contextLoader.getResourceAsStream(resource);
        if (in == null) {
            ClassLoader ownLoader = AppConfig.class.getClassLoader();
            in = ownLoader == null ? null : ownLoader.getResourceAsStream(resource);
        }
        if (in == null) {
            throw new IllegalStateException("配置缺失：classpath 上找不到 " + CLASSPATH_PREFIX + resource
                    + "（来自系统属性 -D" + propertyName + "=" + dir + "，缺省 " + DEFAULT_CONFIG_PATH + "）");
        }
        try (InputStream stream = in) {
            return parseRoot(stream, CLASSPATH_PREFIX + resource);
        } catch (IOException e) {
            throw new IllegalStateException("配置读取失败：" + CLASSPATH_PREFIX + resource, e);
        }
    }

    /** 解析 XML 根元素；DTD 关闭，避免启动期解析外部实体（唯一的文件/网络读取入口）。 */
    private static Element parseRoot(InputStream in, String displayName) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            // 配置由部署方提供：仍然关掉 DTD，避免启动期解析外部实体（唯一的文件/网络读取入口）。
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            Document document = builder.parse(in);
            return document.getDocumentElement();
        } catch (ParserConfigurationException | SAXException | IOException e) {
            throw new IllegalStateException("配置解析失败：" + displayName, e);
        }
    }

    /** 收集根元素下<b>所有</b> {@code <KeyValueBatch>} 的纯文本子元素（外部侧同样收全部，不止第一个）。 */
    private static void collectKeyValues(Element root, Map<String, String> target) {
        for (Element batch : childElements(root, KEY_VALUE_BATCH)) {
            for (Element entry : childElements(batch, null)) {
                String text = textOnlyValue(entry);
                if (text == null) {
                    continue;
                }
                String key = entry.getTagName();
                if (target.containsKey(key)) {
                    // 与外部侧一致：先出现的为准；重复键只告警，不覆盖。
                    MainLogger.defaultLog.warn("<AppConfig> key:{} already exist!", key);
                    continue;
                }
                target.put(key, text);
            }
        }
    }

    /** 直接子元素；{@code name} 为 {@code null} 时返回全部子元素（按文档顺序）。 */
    private static Iterable<Element> childElements(Element parent, String name) {
        java.util.List<Element> result = new java.util.ArrayList<Element>();
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node.getNodeType() != Node.ELEMENT_NODE) {
                continue;
            }
            if (name != null && !name.equals(((Element) node).getTagName())) {
                continue;
            }
            result.add((Element) node);
        }
        return result;
    }

    /**
     * 返回一个 {@code <KeyValueBatch>} 子元素的值，<b>逐条复刻外部侧的
     * {@code Element.isTextOnly()} + {@code Element.getTextTrim()}</b>；不是纯文本元素时返回 {@code null}。
     *
     * <p>三条容易读错的地方（都是 dom4j 源码里的实际行为，不是推测）：
     * <ul>
     *   <li><b>空元素算纯文本</b>：{@code isTextOnly()} 在内容为空时返回 {@code true}，
     *       {@code getTextTrim()} 返回 {@code ""}。所以 {@code <A></A>} 在外部侧是<b>存在的键</b>、
     *       值为空串；跳过它就等于把「配了但配成空」变成「没配」。</li>
     *   <li><b>注释算纯文本但不贡献文本</b>：{@code Comment} 实现 {@code CharacterData}，
     *       所以 {@code isTextOnly()} 为 {@code true}；而 {@code getText()} 只拼接
     *       TEXT / CDATA / 实体引用，注释贡献空串。于是 {@code <A><!--x-->3</A>} 读出来是 {@code 3}。</li>
     *   <li><b>CDATA 算纯文本</b>：{@code CDATA} 也实现 {@code CharacterData}，文本会被拼进来。</li>
     * </ul>
     * 反过来，<b>子元素</b>、{@code ProcessingInstruction}、实体引用会让 {@code isTextOnly()} 为
     * {@code false}，整条跳过。
     *
     * <p>归一化也照抄 {@code getTextTrim()}：先用 {@code StringTokenizer}（默认分隔符
     * 空格 / {@code \t} / {@code \n} / {@code \r} / {@code \f}）切词、再用单个空格拼回 ——
     * 也就是<b>内部连续空白压成一个空格</b>，而不只是去首尾。
     */
    private static String textOnlyValue(Element element) {
        StringBuilder text = new StringBuilder();
        for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
            switch (node.getNodeType()) {
                case Node.TEXT_NODE:
                case Node.CDATA_SECTION_NODE:
                    text.append(node.getNodeValue());
                    break;
                case Node.COMMENT_NODE:
                    // 外部侧把注释也算进 isTextOnly，但它对 getText() 没有贡献（空串），这里同样跳过。
                    break;
                default:
                    // 子元素 / ProcessingInstruction / 实体引用：外部侧 isTextOnly() 为 false，整条跳过。
                    return null;
            }
        }
        return trimLikeDom4j(text);
    }

    /**
     * 复刻 dom4j {@code AbstractBranch.getTextTrim()}：按空白切词后用单个空格重拼。
     *
     * <p>为什么不用 {@code String.trim()} + 正则：{@code StringTokenizer} 的分隔符集合是
     * 空格 / {@code \t} / {@code \n} / {@code \r} / {@code \f}，<b>不含</b>其它 Unicode 空白
     * （如不换行空格 {@code \u00A0}）；换成 {@code \\s+} 会把后者也压掉，于是「配置里带了个
     * 不换行空格」在两套引擎下得到不同的值。这里逐字符判断，保持与外部侧同一集合。
     */
    private static String trimLikeDom4j(CharSequence text) {
        StringBuilder result = new StringBuilder(text.length());
        boolean separatorPending = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f') {
                separatorPending = result.length() > 0;
                continue;
            }
            if (separatorPending) {
                result.append(' ');
                separatorPending = false;
            }
            result.append(c);
        }
        return result.toString();
    }
}
